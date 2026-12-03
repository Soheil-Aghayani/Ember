//! IPC bridge to Ember's packaged Windows adapter for the separately licensed Arman VPN core.
use serde_json::{json, Value};
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{self, Receiver, Sender, TryRecvError};
use std::sync::Mutex;

pub struct FirefoxBridge {
    data_dir: PathBuf,
    child: Mutex<Option<Child>>,
    input: Mutex<Option<ChildStdin>>,
    messages: Mutex<Receiver<Value>>,
    sender: Sender<Value>,
    next_id: AtomicU64,
}

impl FirefoxBridge {
    pub fn new(data_dir: PathBuf) -> Self {
        let (sender, messages) = mpsc::channel();
        Self {
            data_dir,
            child: Mutex::new(None),
            input: Mutex::new(None),
            messages: Mutex::new(messages),
            sender,
            next_id: AtomicU64::new(1),
        }
    }

    pub fn request(&self, action: &str, code: Option<&str>) -> Result<(), String> {
        let payload = code.map(|code| json!({ "code": code })).unwrap_or_else(|| json!({}));
        self.request_with(action, payload)
    }

    pub fn sign_in(&self, email: &str, password: &str) -> Result<(), String> {
        self.request_with("signIn", json!({ "email": email, "password": password }))
    }

    pub fn submit_code(&self, code: &str) -> Result<(), String> {
        self.request_with("submitCode", json!({ "code": code }))
    }

    pub fn configure_relay(&self, endpoint: &str, secret: &str) -> Result<(), String> {
        self.request_with(
            "configureRelay",
            json!({ "endpoint": endpoint, "secret": secret, "understandsAccountData": true }),
        )
    }

    fn request_with(&self, action: &str, payload: Value) -> Result<(), String> {
        self.ensure_started()?;
        let id = self.next_id.fetch_add(1, Ordering::Relaxed);
        let mut request = json!({ "id": id, "action": action });
        if let (Some(target), Some(fields)) = (request.as_object_mut(), payload.as_object()) {
            target.extend(fields.iter().map(|(key, value)| (key.clone(), value.clone())));
        }
        let mut input = self.input.lock().map_err(|_| "Firefox VPN engine is unavailable.".to_string())?;
        let stdin = input.as_mut().ok_or_else(|| "Firefox VPN engine is not running.".to_string())?;
        writeln!(stdin, "{request}").map_err(|_| "Could not send a command to Firefox VPN.".to_string())?;
        stdin.flush().map_err(|_| "Could not send a command to Firefox VPN.".to_string())
    }

    pub fn drain(&self) -> Vec<Value> {
        let Ok(receiver) = self.messages.lock() else { return Vec::new() };
        let mut events = Vec::new();
        loop {
            match receiver.try_recv() {
                Ok(event) => events.push(event),
                Err(TryRecvError::Empty | TryRecvError::Disconnected) => break,
            }
        }
        events
    }

    pub fn shutdown(&self) {
        if let Ok(mut input) = self.input.lock() {
            input.take();
        }
        if let Ok(mut child) = self.child.lock() {
            if let Some(mut process) = child.take() {
                stop_child(&mut process);
            }
        }
    }

    fn ensure_started(&self) -> Result<(), String> {
        let mut child_slot = self.child.lock().map_err(|_| "Firefox VPN engine is unavailable.".to_string())?;
        if let Some(child) = child_slot.as_mut() {
            if child.try_wait().map_err(|_| "Firefox VPN engine stopped unexpectedly.".to_string())?.is_none() {
                return Ok(());
            }
            *child_slot = None;
            if let Ok(mut input) = self.input.lock() { *input = None; }
        }

        let executable = engine_executable().ok_or_else(|| {
            "The Firefox VPN engine is missing from this build. Rebuild Ember with the Firefox engine package.".to_string()
        })?;
        let mut command = Command::new(&executable);
        command
            .arg("--firefox-vpn-engine")
            .arg("--data-dir")
            .arg(&self.data_dir)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null());
        if std::env::var_os("EMBER_FIREFOX_CORE").is_none() {
            let repository = Path::new(env!("CARGO_MANIFEST_DIR")).join("..").join("..");
            let candidates = [
                executable.parent().map(|directory| directory.join("arman-vpn-core.exe")),
                Some(repository.join("desktop").join("build").join("arman-core").join("Arman VPN")
                    .join("core").join("arman-vpn-core.exe")),
            ];
            if let Some(core) = candidates.into_iter().flatten().find(|path| path.is_file()) {
                command.env("EMBER_FIREFOX_CORE", core);
            }
        }
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            command.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
        }
        let mut child = command.spawn().map_err(|error| format!("Could not start Firefox VPN: {error}"))?;
        let stdout = child.stdout.take().ok_or_else(|| "Firefox VPN did not open its status channel.".to_string())?;
        let stdin = child.stdin.take().ok_or_else(|| "Firefox VPN did not open its command channel.".to_string())?;
        let events = self.sender.clone();
        std::thread::Builder::new()
            .name("ember-firefox-ipc".into())
            .spawn(move || {
                for line in BufReader::new(stdout).lines() {
                    let Ok(line) = line else { break };
                    if let Ok(event) = serde_json::from_str::<Value>(&line) {
                        if events.send(event).is_err() { return; }
                    }
                }
                let _ = events.send(json!({ "event": "processExited" }));
            })
            .map_err(|error| format!("Could not start Firefox VPN status reader: {error}"))?;
        *self.input.lock().map_err(|_| "Firefox VPN engine is unavailable.".to_string())? = Some(stdin);
        *child_slot = Some(child);
        Ok(())
    }
}

impl Drop for FirefoxBridge {
    fn drop(&mut self) {
        if let Ok(input) = self.input.get_mut() { input.take(); }
        if let Ok(child) = self.child.get_mut() {
            if let Some(mut process) = child.take() {
                stop_child(&mut process);
            }
        }
    }
}

fn stop_child(process: &mut Child) {
    for _ in 0..240 {
        match process.try_wait() {
            Ok(Some(_)) => return,
            Ok(None) => std::thread::sleep(std::time::Duration::from_millis(50)),
            Err(_) => break,
        }
    }
    let _ = process.kill();
    let _ = process.wait();
}

fn engine_executable() -> Option<PathBuf> {
    if let Some(path) = std::env::var_os("EMBER_FIREFOX_ENGINE") {
        let path = PathBuf::from(path);
        if path.is_file() { return Some(path); }
    }
    let exe_dir = std::env::current_exe().ok()?.parent()?.to_path_buf();
    let mut candidates = vec![
        exe_dir.join("resources").join("firefox-engine").join("Ember.exe"),
        exe_dir.join("firefox-engine").join("Ember.exe"),
    ];
    let source_root = Path::new(env!("CARGO_MANIFEST_DIR")).join("..").join("..");
    candidates.push(
        source_root.join("desktop").join("build").join("compose").join("binaries")
            .join("main").join("app").join("Ember").join("Ember.exe"),
    );
    candidates.into_iter().find(|path| path.is_file())
}
