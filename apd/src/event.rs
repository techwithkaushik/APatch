use crate::sepolicy::get_policy_main;
use anyhow::{Context, Result};
use libc::SIGPWR;
use log::{info, warn};
use notify::{
    Config, Event, EventKind, INotifyWatcher, RecursiveMode, Watcher,
    event::{ModifyKind, RenameMode},
};
use signal_hook::{consts::signal::*, iterator::Signals};
use std::{
    env, fs,
    fs::OpenOptions,
    io::Write,
    os::unix::{fs::PermissionsExt, process::CommandExt},
    path::{Path, PathBuf},
    process::Command,
    sync::{Arc, Mutex},
    thread,
    time::Duration,
};

use crate::{
    assets, defs, lua, metamodule, module, restorecon, supercall,
    supercall::{init_load_su_path, refresh_ap_package_list},
    utils::{self, switch_cgroups},
};

pub fn report_kernel(superkey: Option<String>, event: &str, state: &str) {
    let args = [
        superkey.unwrap_or("su".to_string()),
        "event".to_string(),
        event.to_string(),
        state.to_string(),
    ];
    let args_ref: Vec<&str> = args.iter().map(|s| s.as_str()).collect();
    // Best-effort notification to the kernel; a failed report must not abort
    // boot stages such as post-fs-data.
    if let Err(e) = utils::run_command("truncate", &args_ref, None)
        .and_then(|mut child| child.wait().map_err(anyhow::Error::from))
    {
        warn!("report kernel event {event}/{state} failed: {e}");
    }
}

/// Persist post-fs-data checkpoints before any fallible boot operation.
/// Android logcat/kernel ring buffers may roll over before a bugreport is collected.
fn post_fs_checkpoint(stage: &str) {
    let result = (|| -> std::io::Result<()> {
        fs::create_dir_all(defs::APATCH_LOG_FOLDER)?;
        // This helper creates the log directory before the regular log setup
        // runs. Enforce APatch's private directory mode here as well, otherwise
        // the later "if missing" chmod is skipped and umask(0) leaves it open.
        fs::set_permissions(
            defs::APATCH_LOG_FOLDER,
            fs::Permissions::from_mode(0o700),
        )?;
        let path = Path::new(defs::APATCH_LOG_FOLDER).join("post-fs-data.trace");
        let mut file = OpenOptions::new().create(true).append(true).open(path)?;
        writeln!(file, "{stage}")?;
        file.sync_data()?;
        Ok(())
    })();
    if let Err(e) = result {
        warn!("post-fs checkpoint '{stage}' could not be persisted: {e}");
    }
}

pub fn on_post_data_fs(superkey: Option<String>) -> Result<()> {
    utils::umask(0);
    post_fs_checkpoint("entered post-fs-data");
    report_kernel(superkey.clone(), "post-fs-data", "before");
    use std::process::Stdio;
    #[cfg(unix)]
    init_load_su_path(&superkey);
    post_fs_checkpoint("su path initialized; building live sepolicy");

    let mut sepol = get_policy_main(&["magiskpolicy".to_string(), "--live".to_string()])?;
    sepol.magisk_rules();
    sepol
        .to_file("/sys/fs/selinux/load")
        .context("Cannot apply policy")?;
    post_fs_checkpoint("live sepolicy applied");

    info!("Re-privilege apd profile after injecting sepolicy");
    supercall::privilege_apd_profile(&superkey);

    // Clear all temporary module configs early
    if let Err(e) = crate::module_config::clear_all_temp_configs() {
        warn!("clear temp configs failed: {e}");
    }

    if utils::has_magisk() {
        warn!("Magisk detected, skip post-fs-data!");
        report_kernel(superkey.clone(), "post-fs-data", "after");
        return Ok(());
    }

    // Create log environment
    if !Path::new(defs::APATCH_LOG_FOLDER).exists() {
        fs::create_dir(defs::APATCH_LOG_FOLDER).expect("Failed to create log folder");
        let permissions = fs::Permissions::from_mode(0o700);
        fs::set_permissions(defs::APATCH_LOG_FOLDER, permissions)
            .expect("Failed to set permissions");
    }
    // Rotate only captured log streams. The post-fs-data trace is a
    // boot checkpoint and must remain available even if a later stage fails.
    let command_string = format!(
        "rm -f {0}*.old.log; for file in {0}logcat.log {0}dmesg.log; do [ -f \"$file\" ] && mv \"$file\" \"$file.old.log\"; done",
        defs::APATCH_LOG_FOLDER
    );
    let mut args = vec!["-c", &command_string];
    // for all file to .old
    let result = utils::run_command("sh", &args, None)?.wait()?;
    if result.success() {
        info!("Successfully deleted .old files.");
    } else {
        info!("Failed to delete .old files.");
    }
    let logcat_path = format!("{}logcat.log", defs::APATCH_LOG_FOLDER);
    let dmesg_path = format!("{}dmesg.log", defs::APATCH_LOG_FOLDER);
    let bootlog = fs::File::create(dmesg_path)?;
    args = vec![
        "-s",
        "9",
        "45s",
        "logcat",
        "-b",
        "main,system,crash",
        "DrmLibFs:S",
        "-f",
        &logcat_path,
        "logcatcher-bootlog:S",
    ];
    let _ = unsafe {
        Command::new("timeout")
            .process_group(0)
            .pre_exec(|| {
                switch_cgroups();
                Ok(())
            })
            .args(args)
            .spawn()
    };
    args = vec!["-s", "9", "120s", "dmesg", "-w"];
    let _result = unsafe {
        Command::new("timeout")
            .process_group(0)
            .pre_exec(|| {
                switch_cgroups();
                Ok(())
            })
            .args(args)
            .stdout(Stdio::from(bootlog))
            .spawn()
    };

    let key = "KERNELPATCH_VERSION";
    match env::var(key) {
        Ok(value) => println!("{}: {}", key, value),
        Err(_) => println!("{} not found", key),
    }

    let key = "KERNEL_VERSION";
    match env::var(key) {
        Ok(value) => println!("{}: {}", key, value),
        Err(_) => println!("{} not found", key),
    }

    let safe_mode = utils::is_safe_mode(superkey.clone());

    if safe_mode {
        // we should still mount modules.img to `/data/adb/modules` in safe mode
        // becuase we may need to operate the module dir in safe mode
        warn!("safe mode, skip common post-fs-data.d scripts");
        // Not redundant with the disable below: ensure_binaries /
        // handle_updated_modules can still fail with `?` before reaching it,
        // and returning early with modules left enabled risks a bootloop.
        if let Err(e) = module::disable_all_modules() {
            warn!("disable all modules failed: {}", e);
        }
    } else {
        // Then exec common post-fs-data scripts
        if let Err(e) = module::exec_common_scripts("post-fs-data.d", true) {
            warn!("exec common post-fs-data scripts failed: {}", e);
        }
    }
    let module_update_dir = defs::MODULE_UPDATE_DIR; //save module place
    let module_dir = defs::MODULE_DIR; // run modules place
    let module_update_flag = Path::new(defs::WORKING_DIR).join(defs::UPDATE_FILE_NAME); // if update ,there will be renewed modules file
    assets::ensure_binaries().with_context(|| "binary missing")?;
    post_fs_checkpoint("APatch binaries verified");

    if Path::new(defs::MODULE_UPDATE_DIR).exists() {
        post_fs_checkpoint("modules_update exists; applying updated modules");
        module::handle_updated_modules().context("Failed to move updated modules into place")?;
        post_fs_checkpoint("updated modules moved; removing modules_update directory");
        fs::remove_dir_all(module_update_dir).context("Failed to remove modules_update directory")?;
        post_fs_checkpoint("modules_update directory removed");
    }

    if safe_mode {
        warn!("safe mode, skip post-fs-data scripts and disable all modules!");
        if let Err(e) = module::disable_all_modules() {
            warn!("disable all modules failed: {}", e);
        }
        return Ok(());
    }

    post_fs_checkpoint("pruning modules");
    if let Err(e) = module::prune_modules() {
        warn!("prune modules failed: {}", e);
        post_fs_checkpoint("module pruning failed");
    } else {
        post_fs_checkpoint("module pruning completed");
    }

    if let Err(e) = restorecon::restorecon() {
        warn!("restorecon failed: {}", e);
    }

    // load sepolicy.rule
    if module::load_sepolicy_rule().is_err() {
        warn!("load sepolicy.rule failed");
    }

    if let Err(e) = metamodule::exec_mount_script(module_dir) {
        warn!("execute metamodule mount failed: {e}");
    }

    // exec modules post-fs-data scripts
    // TODO: Add timeout
    if let Err(e) = module::exec_stage_script("post-fs-data", true) {
        warn!("exec post-fs-data scripts failed: {}", e);
    }
    if let Err(e) = lua::exec_stage_lua("post-fs-data", true, superkey.as_deref().unwrap_or("")) {
        warn!("Failed to exec post-fs-data lua: {}", e);
    }
    // load system.prop
    if let Err(e) = module::load_system_prop() {
        warn!("load system.prop failed: {}", e);
    }

    info!("remove update flag");
    let _ = fs::remove_file(module_update_flag);

    run_stage("post-mount", superkey.clone(), true);

    env::set_current_dir("/").with_context(|| "failed to chdir to /")?;
    report_kernel(superkey, "post-fs-data", "after");
    post_fs_checkpoint("post-fs-data completed");
    Ok(())
}

fn run_stage(stage: &str, superkey: Option<String>, block: bool) {
    utils::umask(0);

    if utils::has_magisk() {
        warn!("Magisk detected, skip {stage}");
        return;
    }

    if utils::is_safe_mode(superkey.clone()) {
        warn!("safe mode, skip {stage} scripts");
        if let Err(e) = module::disable_all_modules() {
            warn!("disable all modules failed: {}", e);
        }
        return;
    }

    // execute metamodule stage script first (priority)
    if let Err(e) = metamodule::exec_stage_script(stage, block) {
        warn!("Failed to exec metamodule {stage} script: {e}");
    }

    if let Err(e) = module::exec_common_scripts(&format!("{stage}.d"), block) {
        warn!("Failed to exec common {stage} scripts: {e}");
    }
    if let Err(e) = module::exec_stage_script(stage, block) {
        warn!("Failed to exec {stage} scripts: {e}");
    }
    if let Err(e) = lua::exec_stage_lua(stage, block, superkey.as_deref().unwrap_or("")) {
        warn!("Failed to exec {stage} lua: {e}");
    }
}

pub fn on_services(superkey: Option<String>) -> Result<()> {
    info!("on_services triggered!");
    run_stage("service", superkey, false);

    Ok(())
}

fn boot_completed_checkpoint(stage: &str) {
    let result = (|| -> std::io::Result<()> {
        fs::create_dir_all(defs::APATCH_LOG_FOLDER)?;
        fs::set_permissions(
            defs::APATCH_LOG_FOLDER,
            fs::Permissions::from_mode(0o700),
        )?;
        let path = Path::new(defs::APATCH_LOG_FOLDER).join("boot-completed.trace");
        let mut file = OpenOptions::new().create(true).append(true).open(path)?;
        writeln!(file, "{stage}")?;
        file.sync_data()?;
        Ok(())
    })();
    if let Err(e) = result {
        warn!("boot-completed checkpoint '{stage}' could not be persisted: {e}");
    }
}

fn run_uid_monitor() -> Result<()> {
    info!("Trigger run_uid_monitor!");

    let mut command = Command::new("/data/adb/apd");
    command.process_group(0);
    unsafe {
        command.pre_exec(|| {
            switch_cgroups();
            Ok(())
        });
    }
    command.arg("uid-listener");
    command
        .spawn()
        .context("[run_uid_monitor] Failed to spawn uid listener")?;
    Ok(())
}

fn refresh_package_permissions() {
    // Do the first refresh in the boot-completed process, before detaching
    // the long-running watcher. This guarantees a one-shot restore even if
    // spawning the listener later fails.
    let mutex = Arc::new(Mutex::new(()));
    refresh_ap_package_list(c"su", &mutex);
    report_kernel(None, "uid_listener", "initial-package-list-loaded");
}

pub fn on_boot_completed(superkey: Option<String>) -> Result<()> {
    info!("on_boot_completed triggered!");
    boot_completed_checkpoint("entered boot-completed");

    run_stage("boot-completed", superkey, false);
    boot_completed_checkpoint("boot-completed scripts finished");

    refresh_package_permissions();
    boot_completed_checkpoint("persisted package permissions replayed");

    if let Err(e) = run_uid_monitor() {
        boot_completed_checkpoint("uid listener spawn failed");
        warn!("Failed to start uid listener: {e:#}");
        return Err(e);
    }
    boot_completed_checkpoint("uid listener spawned");
    Ok(())
}

pub fn start_uid_listener() -> Result<()> {
    info!("start_uid_listener triggered!");
    println!("[start_uid_listener] Registering...");

    // create inotify instance
    const SYS_PACKAGES_LIST_TMP: &str = "/data/system/packages.list.tmp";
    let sys_packages_list_tmp = PathBuf::from(&SYS_PACKAGES_LIST_TMP);
    let dir: PathBuf = sys_packages_list_tmp.parent().unwrap().into();

    let (tx, rx) = std::sync::mpsc::channel();
    let tx_clone = tx.clone();
    let mutex = Arc::new(Mutex::new(()));

    {
        let mutex_clone = mutex.clone();
        thread::spawn(move || {
            let mut signals = Signals::new([SIGTERM, SIGINT, SIGPWR]).unwrap();
            if let Some(sig) = signals.forever().next() {
                log::warn!("[shutdown] Caught signal {sig}, refreshing package list...");
                let skey = c"su";
                refresh_ap_package_list(skey, &mutex_clone);
            }
        });
    }

    let mut watcher = INotifyWatcher::new(
        move |ev: notify::Result<Event>| match ev {
            Ok(Event {
                kind: EventKind::Modify(ModifyKind::Name(RenameMode::Both)),
                paths,
                ..
            }) => {
                if paths.contains(&sys_packages_list_tmp) {
                    info!("[uid_monitor] System packages list changed, sending to tx...");
                    tx_clone.send(false).unwrap()
                }
            }
            Err(err) => warn!("inotify error: {err}"),
            _ => (),
        },
        Config::default(),
    )?;

    watcher.watch(dir.as_ref(), RecursiveMode::NonRecursive)?;

    // The initial package-config replay runs synchronously in
    // on_boot_completed before this watcher is spawned. Here we only process
    // subsequent PackageManager changes.
    let mut debounce = false;
    while let Ok(delayed) = rx.recv() {
        if delayed {
            debounce = false;
            let skey = c"su";
            refresh_ap_package_list(skey, &mutex);
            report_kernel(None, "uid_listener", "package-list-updated");
        } else if !debounce {
            thread::sleep(Duration::from_secs(1));
            debounce = true;
            tx.send(true)?;
        }
    }

    Ok(())
}

/// Emulate a system reboot: restart the Android framework (`stop` / `start`)
/// and re-apply the service and boot-completed stages. Used by jailbreak mode so that a runtime-loaded
/// `kernelpatch.ko` stays active (a full reboot would drop it).
pub fn soft_reboot(superkey: Option<String>) -> Result<()> {
    use std::process::Command;

    // Detach from the caller (app root shell) first: `stop` tears down the
    // framework including the app/zygote tree this process was spawned from, so
    // without daemonizing the `start` below would never be reached.
    utils::daemonize()?;

    info!("emulating soft reboot!");
    utils::switch_mnt_ns(1)?;
    std::env::set_current_dir("/").with_context(|| "failed to chdir to /")?;

    if let Err(e) = crate::resetprop::set_prop("sys.boot_completed", "0") {
        warn!("reset boot completed failed: {e}");
    }

    info!("stop");
    let status = Command::new("stop").status().context("stop failed")?;
    if !status.success() {
        warn!("stop exited with status: {status}");
    }

    info!("post-fs-data");
    // Never abort the soft reboot here: the framework must always be restarted.
    // The daemonized stdin (dev null) keeps the supercall/truncate redirects from
    // blocking, so re-applying the boot stages is safe.
    if let Err(e) = on_post_data_fs(superkey.clone()) {
        warn!("post-fs-data failed during soft reboot: {e:#}");
    }

    info!("start");
    let status = Command::new("start").status().context("start failed")?;
    if !status.success() {
        warn!("start exited with status: {status}");
    }

    info!("services");
    on_services(superkey.clone())?;

    // A real boot fires boot-completed once the framework is up; do the same.
    wait_boot_completed(Duration::from_secs(120));
    run_stage("boot-completed", superkey, false);
    refresh_package_permissions();
    run_uid_monitor()?;

    Ok(())
}

/// Block until `sys.boot_completed` is `1`, or `timeout` elapses.
fn wait_boot_completed(timeout: Duration) {
    let step = Duration::from_secs(1);
    let mut waited = Duration::ZERO;
    while utils::getprop("sys.boot_completed").as_deref() != Some("1") {
        if waited >= timeout {
            warn!("sys.boot_completed not set after {timeout:?}, run boot-completed anyway");
            return;
        }
        thread::sleep(step);
        waited += step;
    }
}
