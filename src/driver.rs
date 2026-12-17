//! qapilot's own Android agent (android-agent/Agent.java): a small Java server that app_process runs as the shell user
//! — nothing is installed on the device. It holds a UiAutomation connection and reads the screen (every window, without
//! waiting for the app to be idle) and types; taps, swipes, keys and screenshots go over adb directly (device.rs).
//! Built on first use with the Android SDK (android-agent/build.sh), pushed to /data/local/tmp, started over adb.
use crate::adb::Adb;
use base64::Engine;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::TcpStream;
use std::path::PathBuf;
use std::time::{Duration, Instant};

/// Device port the agent listens on (localhost only), and the local port forwarded to it.
pub const DEVICE_PORT: u16 = 7102;
pub const LOCAL_PORT: u16 = 7102;
const CLASS: &str = "io.qapilot.Agent";
const SOURCE: &str = include_str!("../android-agent/Agent.java");
const LOG: &str = "/data/local/tmp/qapilot-agent.log";

/// The agent's version: a hash of its source, so a changed agent is rebuilt, pushed and restarted by itself.
fn version() -> String {
    let h = SOURCE.bytes().fold(0xcbf29ce484222325u64, |h, b| (h ^ b as u64).wrapping_mul(0x100000001b3));
    format!("{:016x}", h)[..12].to_string()
}

fn remote_jar() -> String {
    format!("/data/local/tmp/qapilot-agent-{}.jar", version())
}

/// The built agent on this machine (built once per version).
fn local_jar() -> Result<PathBuf, String> {
    let jar = crate::home().join("android-agent").join(format!("agent-{}.jar", version()));
    if jar.is_file() {
        return Ok(jar);
    }
    let script = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("android-agent").join("build.sh");
    let out = std::process::Command::new("bash").arg(&script).arg(&jar).output().map_err(|e| format!("android-agent/build.sh: {e}"))?;
    if !out.status.success() || !jar.is_file() {
        return Err(format!("building the Android agent failed: {}", String::from_utf8_lossy(&out.stderr).trim()));
    }
    Ok(jar)
}

pub struct Driver {
    pub adb: Adb,
    /// The running agent is this version (checked once per process: an older one answers too, and is replaced).
    checked: std::cell::Cell<bool>,
}

impl Driver {
    pub fn new(serial: &str) -> Self {
        Driver { adb: Adb::new(serial), checked: std::cell::Cell::new(false) }
    }

    /// One request to the agent: "<cmd>\n" → "OK|ERR <n>\n" + n bytes.
    fn request(cmd: &str, timeout: Duration) -> Result<Result<Vec<u8>, String>, String> {
        let mut s = TcpStream::connect_timeout(&([127, 0, 0, 1], LOCAL_PORT).into(), Duration::from_secs(2)).map_err(|e| format!("agent connect: {e}"))?;
        s.set_read_timeout(Some(timeout)).ok();
        s.write_all(format!("{cmd}\n").as_bytes()).map_err(|e| format!("agent write: {e}"))?;
        let mut r = BufReader::new(s);
        let mut head = String::new();
        r.read_line(&mut head).map_err(|e| format!("agent read: {e}"))?;
        let (status, n) = head.trim().split_once(' ').ok_or_else(|| format!("agent: no answer to {}", cmd.split(' ').next().unwrap_or("")))?;
        let mut body = vec![0u8; n.parse().map_err(|_| format!("agent: bad answer {head:?}"))?];
        r.read_exact(&mut body).map_err(|e| format!("agent read: {e}"))?;
        Ok(if status == "OK" { Ok(body) } else { Err(format!("agent: {}", String::from_utf8_lossy(&body))) })
    }

    /// A request, starting the agent first when it is not running (first call, emulator restarted or restored).
    fn call(&self, cmd: &str, timeout: Duration) -> Result<Vec<u8>, String> {
        if !self.checked.get() {
            self.start()?;
            self.checked.set(true);
        }
        match Self::request(cmd, timeout) {
            Ok(answer) => return answer,
            Err(_) => self.start()?,
        }
        Self::request(cmd, timeout)?
    }

    /// Running, and the version this qapilot was built with.
    pub fn alive(&self) -> bool {
        matches!(Self::request("ping", Duration::from_secs(2)), Ok(Ok(v)) if v == version().as_bytes())
    }

    /// Starts the agent on the device (built and pushed once per version) and waits until it answers.
    pub fn start(&self) -> Result<(), String> {
        self.adb.forward(LOCAL_PORT, DEVICE_PORT)?;
        if self.alive() {
            return Ok(());
        }
        // Only one UiAutomation client can hold a device: an older agent, or another tool's driver left running (an
        // emulator snapshot keeps its processes — Maestro's, for one), would keep this one from connecting.
        self.release()?;
        let jar = remote_jar();
        if !self.adb.shell(&format!("ls {jar} 2>/dev/null"))?.contains(&jar) {
            let local = local_jar()?;
            let _ = self.adb.shell("rm -f /data/local/tmp/qapilot-agent-*.jar");
            let out = std::process::Command::new(crate::adb::bin()).args(["-s", &self.adb.serial, "push"]).arg(&local).arg(&jar).output().map_err(|e| format!("adb push: {e}"))?;
            if !out.status.success() {
                return Err(format!("pushing the agent to {} failed: {}", self.adb.serial, String::from_utf8_lossy(&out.stderr).trim()));
            }
        }
        // nohup: without it the agent dies with the adb shell session that started it.
        self.adb.spawn(&format!("CLASSPATH={jar} nohup app_process /system/bin {CLASS} {DEVICE_PORT} {} {LOG} >/dev/null 2>&1 &", version()))?;
        let t0 = Instant::now();
        while t0.elapsed() < Duration::from_secs(15) {
            std::thread::sleep(Duration::from_millis(150));
            if self.alive() {
                return Ok(());
            }
        }
        let log = self.adb.shell(&format!("tail -5 {LOG} 2>/dev/null")).unwrap_or_default();
        Err(format!("the Android agent did not start within 15 s{}", if log.trim().is_empty() { String::new() } else { format!(":\n{}", log.trim()) }))
    }

    /// Stops the agent (and frees UiAutomation for another tool).
    pub fn release(&self) -> Result<(), String> {
        let _ = Self::request("quit", Duration::from_secs(2));
        // `[.]`: the pattern must not match this shell command itself, or pkill ends it before the rest runs.
        self.adb.shell("pkill -f 'io[.]qapilot[.]Agent'; am force-stop dev.mobile.maestro 2>/dev/null; am force-stop dev.mobile.maestro.test 2>/dev/null; true").map(|_| ())
    }

    pub fn device_info(&self) -> Result<(u32, u32), String> {
        let r = String::from_utf8_lossy(&self.call("info", Duration::from_secs(5))?).into_owned();
        let mut it = r.split_whitespace().map(|v| v.parse::<u32>().unwrap_or(0));
        Ok((it.next().unwrap_or(0), it.next().unwrap_or(0)))
    }

    /// The UI hierarchy as XML (uiautomator format, every window), read without waiting for the app to be idle.
    pub fn hierarchy(&self) -> Result<String, String> {
        Ok(String::from_utf8_lossy(&self.call("tree", Duration::from_secs(15))?).into_owned())
    }

    pub fn input_text(&self, text: &str) -> Result<(), String> {
        let b64 = base64::engine::general_purpose::STANDARD.encode(text.as_bytes());
        self.call(&format!("type {b64}"), Duration::from_secs(30)).map(|_| ())
    }

    pub fn erase(&self, n: u32) -> Result<(), String> {
        self.call(&format!("erase {n}"), Duration::from_secs(20)).map(|_| ())
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn the_version_follows_the_source() {
        let v = super::version();
        assert_eq!(v.len(), 12);
        assert!(v.chars().all(|c| c.is_ascii_hexdigit()));
        assert!(super::remote_jar().ends_with(&format!("{v}.jar")));
    }
}
