package me.bmax.apatch.ui.page.patch.utils

import android.net.Uri
import android.os.Build
import android.os.Environment
import android.system.Os
import android.util.Log
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ShellUtils
import com.topjohnwu.superuser.io.SuFile
import com.topjohnwu.superuser.nio.ExtendedFile
import com.topjohnwu.superuser.nio.FileSystemManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.bmax.apatch.APApplication
import me.bmax.apatch.BuildConfig
import me.bmax.apatch.apApp
import me.bmax.apatch.ui.page.kpm.KPModel
import me.bmax.apatch.ui.page.patch.PatchMode
import me.bmax.apatch.ui.page.patch.PatchUiState
import me.bmax.apatch.util.Version
import me.bmax.apatch.util.copyAndClose
import me.bmax.apatch.util.copyAndCloseOut
import me.bmax.apatch.util.dataDir
import me.bmax.apatch.util.inputStream
import me.bmax.apatch.util.shellForResult
import me.bmax.apatch.util.streamShellOutput
import me.bmax.apatch.util.writeTo
import org.ini4j.Ini
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.StringReader

private const val TAG = "PatchEngine"

class PatchEngine(
    private val shell: Shell,
    private val onLog: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onStateUpdate: (PatchUiState.() -> PatchUiState) -> Unit
) {
    val patchDir: ExtendedFile = FileSystemManager.getLocal().getFile(apApp.filesDir.parent, "patch")
    var srcBoot: ExtendedFile = patchDir.getChildFile("boot.img")
    var isPrepared = false

    suspend fun prepareEnv() = withContext(Dispatchers.IO) {
        // Validate every ABI-specific dependency before touching the existing
        // patch workspace or migrating the user's boot image.
        // kptools is the only bundled executable required by the current
        // patch scripts. They run under Android's system shell; BusyBox and
        // the legacy kpatch CLI are not invoked by this flow.
        // bootctl is only needed by optional next-slot installation.
        val requiredExecs = listOf("libkptools.so")
        val optionalExecs = listOf("libbootctl.so")
        val info = apApp.applicationInfo
        val nativeLibDir = File(info.nativeLibraryDir)
        val missingExecutables = requiredExecs.filterNot { File(nativeLibDir, it).isFile }
        val availableExecutables = (requiredExecs + optionalExecs)
            .filter { File(nativeLibDir, it).isFile }
        if (missingExecutables.isNotEmpty()) {
            val message = buildString {
                append("Boot image patching is unavailable for this build. Missing native tools: ")
                append(missingExecutables.joinToString())
                append(". These tools must be built for the device ABI; ARM64 binaries cannot be used by ARM32.")
            }
            onError(message)
            throw IOException(message)
        }
        if ("kpimg" !in (apApp.assets.list("") ?: emptyArray())) {
            val message = "Boot image patching is unavailable: the required ARM64 KernelPatch payload is missing."
            onError(message)
            throw IOException(message)
        }

        val libs = availableExecutables.map { File(nativeLibDir, it) }

        // Preserve the original image outside the temporary workspace before
        // attempting the canonical /data/adb/ap migration. Patch-only mode may
        // run before root storage is available; its private backup must survive.
        runCatching { preserveOriImagePrivately() }
        try {
            migrateOriImage()
        } catch (e: Exception) {
            if (!privateOriBackup.let { it.isFile && it.length() > 0L }) throw e
            Log.w(TAG, "canonical backup migration deferred; private original backup retained", e)
        }
        patchDir.deleteRecursively()
        patchDir.mkdirs()

        for (lib in libs) {
            val name = lib.name.substring(3, lib.name.length - 3)
            val dest = File(patchDir, name)

            try {
                if (dest.exists() || dest.isSymbolicLink()) { dest.delete() }
                Os.symlink(lib.path, dest.absolutePath)
            } catch (e: Exception) {
                Log.w(TAG, "Symlink failed for $name, falling back to copy: ${e.message}")
                try {
                    lib.inputStream().use { input ->
                        dest.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    dest.setExecutable(true)
                } catch (copyEx: Exception) {
                    onError("Failed to setup binary $name: ${copyEx.message}")
                    throw IOException("Failed to setup binary $name", copyEx)
                }
            }
        }

        for (script in listOf("boot_patch.sh", "boot_unpatch.sh", "boot_extract.sh", "util_functions.sh", "kpimg")) {
            val dest = File(patchDir, script)
            apApp.assets.open(script).writeTo(dest)
        }
        // Execute the packaged tools on-device before exposing patch actions.
        // This catches wrong ELF ABI, linker failures, and unusable kpimg early.
        val shellProbe = shellForResult(
            shell,
            "cd $patchDir",
            "sh -c 'echo APATCH_SYSTEM_SHELL_READY'"
        )
        if (!shellProbe.isSuccess || shellProbe.out.none { it.trim() == "APATCH_SYSTEM_SHELL_READY" }) {
            val detail = shellProbe.err.joinToString("\n").ifBlank { "Android system shell probe failed" }
            val message = "Android system shell is unavailable for boot image patching: $detail"
            onError(message)
            throw IOException(message)
        }

        val kpimgProbe = shellForResult(shell, "cd $patchDir", "./kptools -l -k kpimg")
        if (!kpimgProbe.isSuccess || kpimgProbe.out.isEmpty()) {
            val detail = kpimgProbe.err.joinToString("\n").ifBlank {
                kpimgProbe.out.joinToString("\n").ifBlank { "kptools could not parse kpimg" }
            }
            val message = "ARM64 KernelPatch payload/tool validation failed: $detail"
            onError(message)
            throw IOException(message)
        }
        isPrepared = true
    }

    suspend fun parseKpimg() = withContext(Dispatchers.IO) {
        val result = shellForResult(shell, "cd $patchDir", "./kptools -l -k kpimg")
        if (result.isSuccess) {
            val ini = Ini(StringReader(result.out.joinToString("\n")))
            val kpimg = ini["kpimg"]
            if (kpimg != null) {
                onStateUpdate {
                    copy(
                        kpimgInfo = KPModel.KPImgInfo(
                            kpimg["version"].toString(),
                            kpimg["compile_time"].toString(),
                            kpimg["config"].toString(),
                            "", // manager no longer keeps a separate superkey
                            kpimg["root_superkey"].toString()   // empty
                        )
                    )
                }
            } else {
                onError("parse kpimg error\n")
                throw IOException("parse kpimg error")
            }
        } else {
            val message = result.err.joinToString("\n").ifBlank { "kptools failed" }
            onError(message)
            throw IOException(message)
        }
    }

    suspend fun parseBootimg(
        bootimg: String,
        currentSuperKey: String
    ) = withContext(Dispatchers.IO) {
        val result = shellForResult(
            shell,
            "cd $patchDir",
            "./kptools unpacknolog $bootimg",
            "./kptools -l -i kernel",
        )

        if (result.isSuccess) {
            val ini = Ini(StringReader(result.out.joinToString("\n")))
            Log.d(TAG, "kernel image info: $ini")

            val kernel = ini["kernel"]
            if (kernel == null) {
                onError("empty kernel section")
                onStateUpdate { copy(kimgInfo = KPModel.KImgInfo("", false)) }
                throw IOException("empty kernel section")
            }

            val isPatched = kernel["patched"].toBoolean()
            var validSuperKey = currentSuperKey
            val newExistedExtras = mutableListOf<KPModel.IExtraInfo>()
            var extractedSuperKey = ""

            if (isPatched) {
                extractedSuperKey = ini["kpimg"]?.getOrDefault("superkey", "") ?: ""
                if (checkSuperKeyValidation(extractedSuperKey)) {
                    validSuperKey = extractedSuperKey
                }

                val kpmNum = kernel["extra_num"]?.toInt() ?: ini["extras"]?.get("num")?.toInt()
                if (kpmNum != null && kpmNum > 0) {
                    for (i in 0..<kpmNum) {
                        val extra = ini["extra $i"]
                        if (extra == null) {
                            onError("empty extra section")
                            break
                        }
                        val type = KPModel.ExtraType.valueOf(extra["type"]!!.uppercase())
                        var event = extra["event"].toString()
                        if (event.isEmpty()) event = KPModel.TriggerEvent.PRE_KERNEL_INIT.event

                        if (type == KPModel.ExtraType.KPM) {
                            newExistedExtras.add(KPModel.KPMInfo(
                                type, extra["name"].toString(), event, extra["args"].toString(),
                                extra["version"].toString(), extra["license"].toString(),
                                extra["author"].toString(), extra["description"].toString()
                            ))
                        }
                    }
                }
            }

            onStateUpdate {
                val updatedKpimg = kpimgInfo.apply { superKey = extractedSuperKey }
                copy(
                    kimgInfo = KPModel.KImgInfo(kernel["banner"].toString(), isPatched),
                    kpimgInfo = updatedKpimg,
                    superkey = validSuperKey,
                    existedExtras = newExistedExtras
                )
            }
        } else {
            val message = result.err.joinToString("\n").ifBlank { "kptools failed" }
            onError(message)
            onStateUpdate { copy(kimgInfo = KPModel.KImgInfo("", false)) }
            throw IOException(message)
        }
    }

    suspend fun extractAndParseBootimg(mode: PatchMode, currentSuperKey: String) = withContext(Dispatchers.IO) {
        var cmdBuilder = "boot_extract.sh"
        if (mode == PatchMode.INSTALL_TO_NEXT_SLOT) cmdBuilder += " true"

        val result = shellForResult(shell, "export ASH_STANDALONE=1", "cd $patchDir", "sh $cmdBuilder")

        if (result.isSuccess) {
            val outSlot = result.out.firstOrNull { it.startsWith("SLOT=") }?.removePrefix("SLOT=") ?: ""
            val outDevLine = result.out.firstOrNull { it.startsWith("BOOTIMAGE=") }
            if (outDevLine == null) {
                val message = "No BOOTIMAGE= in boot_extract.sh output"
                onError(message)
                throw IOException(message)
            }
            val outDev = outDevLine.removePrefix("BOOTIMAGE=")

            Log.i(TAG, "current slot: $outSlot")
            Log.i(TAG, "current bootimg: $outDev")
            srcBoot = FileSystemManager.getLocal().getFile(outDev)

            onStateUpdate { copy(bootSlot = outSlot, bootDev = outDev) }
            parseBootimg(outDev, currentSuperKey)
        } else {
            val message = result.err.joinToString("\n").ifBlank { "boot_extract.sh failed" }
            onError(message)
            throw IOException(message)
        }
    }

    suspend fun extractBootFromOta(
        url: String,
        partition: String,
        proxy: String?,
        insecure: Boolean,
        onProgress: (Float?, String) -> Unit,
        onProcessStarted: (Process) -> Unit,
        isCancelled: () -> Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanUrl = url.trim()
        val cleanPartition = partition.trim().ifEmpty { "boot" }
        val targetBoot = patchDir.getChildFile("boot.img")
        srcBoot = targetBoot
        if (targetBoot.exists()) {
            targetBoot.delete()
        }

        val cmd = mutableListOf(
            File(patchDir, "kptools").absolutePath,
            "dump-ota",
            "-p",
            cleanPartition,
            "-o",
            targetBoot.absolutePath,
            "-t",
            "15",
        )
        if (!proxy.isNullOrBlank()) {
            cmd.add("-x")
            cmd.add(proxy.trim())
        }
        if (insecure) {
            cmd.add("-I")
        }
        cmd.add("--")
        cmd.add(cleanUrl)

        onLog("****************************")
        onLog("Extracting '$cleanPartition' from OTA URL...")

        val builder = ProcessBuilder(cmd).apply {
            directory(patchDir)
            redirectErrorStream(true)
        }
        val process = builder.start()
        onProcessStarted(process)

        val pctRegex = Regex("""\((\d+(?:\.\d+)?)%\)""")
        val recentLines = ArrayDeque<String>(12)
        var lastErrorLine: String? = null
        var loggedDoneProgress = false

        try {
            process.inputStream.use { input ->
                val seg = ByteArrayOutputStream()
                val buf = ByteArray(1024)
                var sawCr = false

                fun flushSegment(fromCr: Boolean) {
                    if (seg.size() == 0) return
                    val line = seg.toString(Charsets.UTF_8.name()).trimEnd()
                    seg.reset()
                    if (line.isBlank()) return
                    if (line.startsWith("[+] ")) {
                        val text = line.removePrefix("[+] ").trim()
                        val pct = pctRegex.find(text)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.div(100f)
                        onProgress(pct?.coerceIn(0f, 1f), text)
                        if (!fromCr || (pct != null && pct >= 0.999f && !loggedDoneProgress)) {
                            onLog(line)
                            if (pct != null && pct >= 0.999f) loggedDoneProgress = true
                        }
                    } else {
                        onLog(line)
                        onProgress(null, line)
                        if (line.startsWith("[E]") ||
                            line.contains("error", ignoreCase = true) ||
                            line.contains("invalid", ignoreCase = true) ||
                            line.contains("failed", ignoreCase = true)
                        ) {
                            lastErrorLine = line
                        }
                        if (recentLines.size >= 10) recentLines.removeFirst()
                        recentLines.addLast(line)
                    }
                }

                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    for (i in 0 until read) {
                        val b = buf[i].toInt() and 0xFF
                        when (b) {
                            '\r'.code -> {
                                flushSegment(true)
                                sawCr = true
                            }
                            '\n'.code -> {
                                flushSegment(sawCr)
                                sawCr = false
                            }
                            else -> {
                                sawCr = false
                                seg.write(b)
                            }
                        }
                    }
                }
                flushSegment(sawCr)
            }

            val exitCode = process.waitFor()
            val ok = !isCancelled() && exitCode == 0 && targetBoot.exists() && targetBoot.length() > 0L
            if (!ok && !isCancelled()) {
                val detail = lastErrorLine
                    ?: recentLines.lastOrNull { it.isNotBlank() }
                    ?: "kptools dump-ota failed (exit code $exitCode)"
                onError(detail)
            }
            ok
        } finally {
            if (process.isAlive) process.destroy()
        }
    }

    suspend fun embedKPM(uri: Uri) = withContext(Dispatchers.IO) {
        val rand = (1..4).map { ('a'..'z').random() }.joinToString("")
        val kpmFileName = "${rand}.kpm"
        val kpmFile: ExtendedFile = patchDir.getChildFile(kpmFileName)

        Log.i(TAG, "copy kpm to: ${kpmFile.path}")
        try {
            uri.inputStream().buffered().use { src ->
                src.copyAndCloseOut(kpmFile.newOutputStream())
            }
        } catch (e: IOException) {
            Log.e(TAG, "Copy kpm error: $e")
        }

        val result = shellForResult(shell, "cd $patchDir", "./kptools -l -M ${kpmFile.path}")

        if (result.isSuccess) {
            val ini = Ini(StringReader(result.out.joinToString("\n")))
            val kpm = ini["kpm"]
            if (kpm != null) {
                val kpmInfo = KPModel.KPMInfo(
                    KPModel.ExtraType.KPM, kpm["name"].toString(),
                    KPModel.TriggerEvent.PRE_KERNEL_INIT.event, "",
                    kpm["version"].toString(), kpm["license"].toString(),
                    kpm["author"].toString(), kpm["description"].toString()
                )
                onStateUpdate {
                    copy(
                        newExtras = newExtras + kpmInfo,
                        newExtrasFileName = newExtrasFileName + kpmFileName
                    )
                }
            }
        } else {
            onError("Invalid KPM\n")
        }
    }

    // Durable app-private copy used when patch-only mode has no writable
    // /data/adb/ap yet. This is app-owned storage, not the temporary workspace.
    private val privateOriBackup: File
        get() = File(apApp.filesDir, "backup/ori.img")

    private fun preserveOriImagePrivately() {
        val existing = privateOriBackup
        if (existing.isFile && existing.length() > 0L) return

        val source = patchDir.getChildFile("ori.img")
        if (!source.isFile || source.length() <= 0L) {
            throw IOException("No valid original boot image is available to preserve")
        }

        val parent = existing.parentFile
            ?: throw IOException("Cannot resolve private backup directory")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Cannot create private original backup directory")
        }

        val expectedLength = source.length()
        val tmp = File(parent, "ori.img.tmp")
        if (tmp.exists() && !tmp.delete()) {
            throw IOException("Cannot remove stale private backup temporary file")
        }
        try {
            source.newInputStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            if (!tmp.isFile || tmp.length() != expectedLength) {
                throw IOException("Private original boot backup failed size verification")
            }
            if (!tmp.renameTo(existing)) {
                throw IOException("Cannot commit private original boot backup")
            }
            if (!existing.isFile || existing.length() != expectedLength) {
                throw IOException("Committed private original boot backup failed verification")
            }
            Log.i(TAG, "preserved original boot image in app-private backup storage")
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            throw e
        }
    }

    // Move the original image to /data/adb/ap, where doUnpatch reads it.
    // A verified app-private copy is retained as a recovery fallback.
    private fun migrateOriImage() {
        try {
            val patchSource = patchDir.getChildFile("ori.img")
            if (patchSource.isFile && patchSource.length() > 0L) {
                preserveOriImagePrivately()
            }

            val dstDir = SuFile("$dataDir/adb/ap/")
            val dst = SuFile(dstDir, "ori.img")
            if (dst.isFile && dst.length() > 0L) {
                Log.i(TAG, "preserving existing original boot backup at ${dst.path}")
                return
            }

            val sources = mutableListOf<SuFile>()
            if (patchSource.isFile && patchSource.length() > 0L) sources.add(patchSource)
            val privateSource = SuFile(privateOriBackup.absolutePath)
            if (privateSource.isFile && privateSource.length() > 0L) sources.add(privateSource)

            val legacyUsers = SuFile("$dataDir/user")
            if (legacyUsers.isDirectory) {
                legacyUsers.listFiles()?.forEach { userDir ->
                    val legacy = SuFile(userDir, "me.bmax.apatch/patch/ori.img")
                    if (legacy.isFile && legacy.length() > 0L) sources.add(legacy)
                }
            }

            val source = sources.firstOrNull()
            if (source == null) {
                if (dst.exists()) {
                    throw IOException("Persistent original boot backup exists but is empty: ${dst.path}")
                }
                Log.i(TAG, "no original boot backup exists yet; migration skipped")
                return
            }
            val sourceLength = source.length()
            if (!dstDir.exists() && !dstDir.mkdirs() && !dstDir.isDirectory) {
                throw IOException("Cannot create persistent APatch backup directory: ${dstDir.path}")
            }

            val tmp = SuFile(dstDir, "ori.img.migrate.tmp")
            if (tmp.exists() && !tmp.delete()) {
                throw IOException("Cannot remove stale backup migration file: ${tmp.path}")
            }
            try {
                source.newInputStream().use { input ->
                    tmp.newOutputStream(false).use { output -> input.copyTo(output) }
                }
                if (!tmp.isFile || tmp.length() != sourceLength) {
                    throw IOException("Original boot backup migration was incomplete: ${source.path}")
                }
                if (dst.exists() && !dst.delete()) {
                    throw IOException("Cannot replace empty original boot backup: ${dst.path}")
                }
                if (!tmp.renameTo(dst)) {
                    throw IOException("Cannot commit migrated original boot backup: ${dst.path}")
                }
                if (!dst.isFile || dst.length() != sourceLength) {
                    throw IOException("Committed original boot backup failed verification: ${dst.path}")
                }
                if (!source.path.equals(privateOriBackup.absolutePath, ignoreCase = false) &&
                    source.path != patchSource.path && !source.delete()
                ) {
                    Log.w(TAG, "persistent backup is safe, but legacy source could not be removed: ${source.path}")
                }
                Log.i(TAG, "migrated ori.img from ${source.path} to ${dst.path}")
            } catch (e: Exception) {
                runCatching { tmp.delete() }
                throw e
            }
        } catch (e: Exception) {
            Log.e(TAG, "migrateOriImage failed", e)
            throw IOException("Cannot safely preserve the original boot image backup: ${e.message}", e)
        }
    }

    suspend fun doUnpatch(bootDev: String) = withContext(Dispatchers.IO) {
        Log.i(TAG, "starting unpatching...")
        // Fallback: migrate any ori.img leftover from older versions.
        migrateOriImage()
        val logs = streamShellOutput(onLog)

        val errors = mutableListOf<String>()
        val stderr = streamShellOutput { line ->
            errors.add(line)
            onLog(line)
        }
        val result = shell.newJob().add(
            // Stop immediately on any failed staging or unpatch command. Cleanup is
            // deliberately unreachable unless boot_unpatch.sh exits successfully.
            "set -e",
            "export ASH_STANDALONE=1",
            "cd $patchDir",
            "test -s /data/adb/ap/ori.img",
            "cp /data/adb/ap/ori.img ori.img",
            "test -s ori.img",
            "sh ./boot_unpatch.sh $bootDev",
            "rm -f ${APApplication.APD_PATH}",
            "rm -rf ${APApplication.APATCH_FOLDER}"
        ).to(logs, stderr).exec()

        if (result.isSuccess) {
            logs.add(" Unpatch successful")
            onStateUpdate { copy(needReboot = true) }
            APApplication.markNeedReboot()
        } else {
            logs.add(" Unpatched failed")
            onError(errors.joinToString("\n"))
        }
        logs.add("****************************")
    }

    suspend fun doPatch(state: PatchUiState, mode: PatchMode, useKey: Boolean) = withContext(Dispatchers.IO) {
        if (mode == PatchMode.INSTALL_TO_NEXT_SLOT && !File(patchDir, "bootctl").isFile) {
            onError("Next-slot installation is unavailable because this build has no compatible bootctl binary. Use patch-only or normal install mode.")
            return@withContext
        }
        if (state.kimgInfo.banner.isEmpty()) {
            onError("Aborting: No valid kernel detected to patch.")
            return@withContext
        }

        Log.d(TAG, "starting patching...")
        val apVer = Version.getManagerVersion().second
        val rand = (1..4).map { ('a'..'z').random() }.joinToString("")
        val outFilename = "apatch_patched_${apVer}_${BuildConfig.buildKPV}_${rand}.img"

        val logs = streamShellOutput(onLog)
        logs.add("****************************")

        var patchCommand = mutableListOf("sh boot_patch.sh \"$0\" \"$@\"")
        var isKpOld = false
        val superkeyToUse = if (useKey && state.superkey.isNotEmpty()) state.superkey else "su"

        if (mode == PatchMode.PATCH_AND_INSTALL || mode == PatchMode.INSTALL_TO_NEXT_SLOT) {
            val KPCheck = shell.newJob().add(
                "${APApplication.SUPERCMD} ${ShellUtils.escapedString(APApplication.superKey)} -Z ${APApplication.MAGISK_SCONTEXT} -c whoami"
            ).exec()
            if (KPCheck.isSuccess && !isSuExecutable()) {
                patchCommand.addAll(0, listOf(
                    APApplication.SUPERCMD, APApplication.superKey, "-Z", APApplication.MAGISK_SCONTEXT, "-c"
                ))
                patchCommand.addAll(listOf(superkeyToUse, srcBoot.path, "true"))
            } else {
                patchCommand = mutableListOf("sh", "boot_patch.sh")
                patchCommand.addAll(listOf(superkeyToUse, srcBoot.path, "true"))
                isKpOld = true
            }
        } else {
            patchCommand.addAll(0, listOf("sh", "-c"))
            patchCommand.addAll(listOf(superkeyToUse, srcBoot.path))
        }

        for (i in state.newExtrasFileName.indices) {
            patchCommand.addAll(listOf("-M", state.newExtrasFileName[i]))
            val extra = state.newExtras[i]
            if (extra.args.isNotEmpty()) patchCommand.addAll(listOf("-A", extra.args))
            if (extra.event.isNotEmpty()) patchCommand.addAll(listOf("-V", extra.event))
            patchCommand.addAll(listOf("-T", extra.type.desc))
        }

        for (extra in state.existedExtras) {
            patchCommand.addAll(listOf("-E", extra.name))
            if (extra.args.isNotEmpty()) patchCommand.addAll(listOf("-A", extra.args))
            if (extra.event.isNotEmpty()) patchCommand.addAll(listOf("-V", extra.event))
            patchCommand.addAll(listOf("-T", extra.type.desc))
        }

        val builder = ProcessBuilder(patchCommand)
        Log.i(TAG, "patchCommand: $patchCommand")
        var succ: Boolean

        if (isKpOld) {
            // boot_patch.sh must run through the root shell (it flashes the boot
            // image), so keep that but quote every argument shell-safely instead
            // of hand-joining with '"'. escapedString single-quotes each element,
            // which suppresses command substitution and quote break-out.
            val resultString = patchCommand.joinToString(" ") { ShellUtils.escapedString(it) }
            val result = shell.newJob().add(
                "export ASH_STANDALONE=1", "cd $patchDir", resultString
            ).to(logs, logs).exec()
            succ = result.isSuccess
        } else {
            builder.environment()["ASH_STANDALONE"] = "1"
            builder.directory(patchDir)
            builder.redirectErrorStream(true)
            val process = builder.start()

            try {
                process.inputStream.bufferedReader().useLines { lines -> lines.forEach(onLog) }
                succ = process.waitFor() == 0
            } finally {
                if (process.isAlive) process.destroy()
            }
        }

        if (!succ) {
            onError(" Patch failed.")
            logs.add("****************************")
            return@withContext
        }

        // Keep a verified app-private copy before attempting the root-owned
        // canonical backup. PATCH_ONLY must still export new-boot.img when the
        // device has no writable /data/adb/ap; the private copy survives cleanup.
        preserveOriImagePrivately()
        try {
            migrateOriImage()
        } catch (e: Exception) {
            if (mode != PatchMode.PATCH_ONLY) throw e
            onLog("- Warning: /data/adb/ap is not writable; original boot backup retained in app-private storage.")
            Log.w(TAG, "deferred canonical backup migration for patch-only output", e)
        }

        if (mode == PatchMode.PATCH_AND_INSTALL) {
            logs.add("- Reboot to finish the installation...")
            onStateUpdate { copy(needReboot = true) }
            APApplication.markNeedReboot()
        } else if (mode == PatchMode.INSTALL_TO_NEXT_SLOT) {
            logs.add("- Connecting boot hal...")
            val bootctlStatus = shell.newJob().add("cd $patchDir", "chmod 0777 $patchDir/bootctl", "./bootctl hal-info").to(logs, logs).exec()
            if (!bootctlStatus.isSuccess) {
                logs.add("[X] Failed to connect to boot hal, you may need switch slot manually")
            } else {
                val currSlot = shellForResult(shell, "cd $patchDir", "./bootctl get-current-slot").out.toString()
                val targetSlot = if (currSlot.contains("0")) 1 else 0
                logs.add("- Switching to next slot: $targetSlot...")

                val setNextActiveSlot = shell.newJob().add("cd $patchDir", "./bootctl set-active-boot-slot $targetSlot").exec()
                if (setNextActiveSlot.isSuccess) {
                    logs.add("- Switch done")
                    logs.add("- Writing boot marker script...")
                    val deBootctl = "${APApplication.APATCH_BIN_FOLDER}bootctl"
                    val markBootableScript = shell.newJob().add(
                        "mkdir -p /data/adb/post-fs-data.d && rm -rf /data/adb/post-fs-data.d/post_ota.sh && touch /data/adb/post-fs-data.d/post_ota.sh",
                        "cp -L $patchDir/bootctl $deBootctl && chmod 0777 $deBootctl",
                        "echo \"chmod 0777 $deBootctl\" > /data/adb/post-fs-data.d/post_ota.sh",
                        "echo \"chown root:root $deBootctl\" >> /data/adb/post-fs-data.d/post_ota.sh",
                        "echo \"$deBootctl mark-boot-successful\" >> /data/adb/post-fs-data.d/post_ota.sh",
                        "echo >> /data/adb/post-fs-data.d/post_ota.sh",
                        "echo \"rm -rf $patchDir\" >> /data/adb/post-fs-data.d/post_ota.sh",
                        "echo >> /data/adb/post-fs-data.d/post_ota.sh",
                        "echo \"rm -f /data/adb/post-fs-data.d/post_ota.sh\" >> /data/adb/post-fs-data.d/post_ota.sh",
                        "chmod 0777 /data/adb/post-fs-data.d/post_ota.sh",
                        "chown root:root /data/adb/post-fs-data.d/post_ota.sh",
                    ).to(logs, logs).exec()
                    if (markBootableScript.isSuccess) logs.add("- Boot marker script write done")
                    else logs.add("[X] Boot marker scripts write failed")
                }
            }
            logs.add("- Reboot to finish the installation...")
            onStateUpdate { copy(needReboot = true) }
            APApplication.markNeedReboot()
        } else if (mode == PatchMode.PATCH_ONLY) {
            val newBootFile = patchDir.getChildFile("new-boot.img")
            val outDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!outDir.exists()) outDir.mkdirs()
            val outPath = File(outDir, outFilename)
            val inputUri = newBootFile.getUri(apApp)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val outUri = createDownloadUri(apApp, outFilename)
                succ = insertDownload(apApp, outUri, inputUri)
            } else {
                newBootFile.inputStream().copyAndClose(outPath.outputStream())
            }

            if (succ) {
                logs.add(" Output file is written to ")
                logs.add(" ${outPath.path}")
            } else {
                logs.add(" Write patched boot.img failed")
            }
        }
        logs.add("****************************")
    }
}
