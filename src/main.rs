// BitChord+ Refresher: keeps sideloaded apps on an iPhone/iPad from expiring, from a Windows PC.
//
// Runs in the background (started at logon). Whenever an iOS device is reachable (USB, or Wi-Fi
// once iTunes "sync over Wi-Fi" is on) and its
// apps were last signed more than REFRESH_AFTER ago, it re-signs and reinstalls, with the Apple ID
// iloader already saved on this PC:
//   - LiveContainer + SideStore (apps inside LiveContainer need nothing more)
//   - standalone SideStore
//   - BitChord+ installed on the home screen (also updated to the newest build)
// and puts the pairing file back for SideStore.
//
// Device pairing, signing and Apple sign-in follow iloader (https://github.com/nab138/iloader,
// MIT, Copyright (c) 2025 nab138) and use its library isideload. It shares iloader's keyring
// entries ("iloader"), so the saved password, anisette state, certificate and pairing are reused.

#![cfg_attr(all(windows, not(debug_assertions)), windows_subsystem = "windows")]

mod pairing;
mod ui;

use std::{
    collections::{HashMap, HashSet},
    path::PathBuf,
    time::Duration,
};

use futures::FutureExt;
use idevice::{
    IdeviceService,
    installation_proxy::InstallationProxyClient,
    provider::UsbmuxdProvider,
    usbmuxd::{Connection, UsbmuxdAddr, UsbmuxdConnection},
};
use isideload::{
    anisette::{AnisetteClientInfo, remote_v3::RemoteV3AnisetteProvider},
    auth::apple_account::{AppleAccount, TwoFactorCallbackParams, TwoFactorCallbackResponse},
    dev::developer_session::DeveloperSession,
    sideload::{
        SideloaderBuilder,
        builder::{ExtensionsBehavior, ExtensionsBehaviorSelection, MaxCertsBehavior},
        sideloader::Sideloader,
    },
    util::{
        callbacks::{ExtensionsBehaviorCallbackBox, MaxCertsCallbackBox},
        keyring_storage::KeyringStorage,
        storage::SideloadingStorage,
    },
};
use serde::{Deserialize, Serialize};
use tracing::{error, info, warn};

const APP_NAME: &str = "BitChord+ 自動續簽";
const KEYRING_SERVICE: &str = "iloader";
/// Re-sign once the last signing is older than this (free certificates last 7 days).
const REFRESH_AFTER: chrono::Duration = chrono::Duration::days(4);
const POLL: Duration = Duration::from_secs(15);
const BITCHORD_BUNDLE: &str = "com.geven.bitchordplus";
const BITCHORD_SOURCE: &str = "https://raw.githubusercontent.com/Geven2442/BitChordPlus/ios-builds/apps.json";
const DEFAULT_ANISETTE: &str = "mac-ani.jkcoxson.com";

type Loader = Sideloader<MaxCertsCallbackBox, ExtensionsBehaviorCallbackBox>;

#[derive(Serialize, Deserialize, Default, Clone)]
struct Config {
    email: String,
    #[serde(default)]
    anisette_server: String,
    /// "auto" (follow what is installed), "stable" or "nightly".
    #[serde(default)]
    channel: String,
    /// UDID → last successful refresh (RFC 3339).
    #[serde(default)]
    last_refresh: HashMap<String, String>,
}

fn data_dir() -> PathBuf {
    let base = std::env::var_os("LOCALAPPDATA")
        .or_else(|| std::env::var_os("HOME"))
        .map(PathBuf::from)
        .unwrap_or_else(std::env::temp_dir);
    base.join("BitChordRefresher")
}

fn config_path() -> PathBuf {
    data_dir().join("config.json")
}

fn load_config() -> Option<Config> {
    let text = std::fs::read_to_string(config_path()).ok()?;
    serde_json::from_str(&text).ok()
}

fn save_config(config: &Config) {
    let _ = std::fs::create_dir_all(data_dir());
    if let Ok(text) = serde_json::to_string_pretty(config) {
        let _ = std::fs::write(config_path(), text);
    }
}

#[tokio::main]
async fn main() {
    let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
    let _ = isideload::init();
    let _ = std::fs::create_dir_all(data_dir());
    let log = tracing_appender_file();
    tracing_subscriber::fmt().with_writer(log).with_ansi(false).init();

    let args: Vec<String> = std::env::args().collect();
    let command = args.get(1).map(String::as_str).unwrap_or("");
    match command {
        "watch" => watch().await,
        "uninstall" => {
            ui::unregister_autostart();
            ui::message(APP_NAME, "已移除開機自動執行。設定檔在：\n".to_string() + &data_dir().display().to_string());
        }
        "now" => {
            let Some(mut config) = load_config() else { return setup_and_watch().await };
            refresh_all_connected(&mut config, true).await;
        }
        _ => setup_and_watch().await,
    }
}

fn tracing_appender_file() -> std::sync::Mutex<std::fs::File> {
    let path = data_dir().join("log.txt");
    // Keep the log small: start over past 2 MB.
    if std::fs::metadata(&path).map(|m| m.len() > 2_000_000).unwrap_or(false) {
        let _ = std::fs::remove_file(&path);
    }
    let file = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(&path)
        .unwrap_or_else(|_| std::fs::File::create(std::env::temp_dir().join("BitChordRefresher.log")).unwrap());
    std::sync::Mutex::new(file)
}

/// First run (double-clicked): ask for the Apple ID, install to %LOCALAPPDATA%, start at logon.
async fn setup_and_watch() {
    let mut config = load_config().unwrap_or_default();
    if config.email.is_empty() {
        let Some(email) = ui::ask(
            APP_NAME,
            "輸入你在 iloader 登入的 Apple ID（Email）。\n會沿用 iloader 存好的密碼與憑證。",
            "",
            false,
        ) else {
            return;
        };
        config.email = email.trim().to_lowercase();
        if config.email.is_empty() {
            return;
        }
    }
    if config.anisette_server.is_empty() {
        config.anisette_server = DEFAULT_ANISETTE.to_string();
    }
    if config.channel.is_empty() {
        config.channel = "auto".to_string();
    }
    if keyring::Entry::new(KEYRING_SERVICE, &config.email)
        .and_then(|e| e.get_password())
        .is_err()
    {
        let Some(password) = ui::ask(
            APP_NAME,
            &format!("找不到 iloader 存好的密碼。\n請輸入 {} 的 Apple ID 密碼（只存在這台電腦的 Windows 認證管理員）。", config.email),
            "",
            true,
        ) else {
            return;
        };
        if let Ok(entry) = keyring::Entry::new(KEYRING_SERVICE, &config.email) {
            let _ = entry.set_password(&password);
        }
    }
    save_config(&config);
    match ui::install_and_register_autostart() {
        Ok(path) => {
            info!("installed to {}", path.display());
            ui::message(
                APP_NAME,
                "設定完成！\n\n之後只要 iPad 用線接上這台電腦，快到期的 App 就會自動續簽（BitChord+ 也會順便更新）。\n\n程式會在背景執行，開機後自動啟動。".to_string(),
            );
            if std::env::current_exe().ok().as_deref() != Some(path.as_path()) {
                let _ = std::process::Command::new(&path).arg("watch").spawn();
                return;
            }
        }
        Err(e) => {
            warn!("autostart failed: {e}");
            ui::message(APP_NAME, format!("無法設定開機自動執行：{e}\n這次會先在背景執行。"));
        }
    }
    watch().await;
}

/// The background loop: a device that shows up (or stays connected) gets refreshed once due.
async fn watch() {
    if !ui::single_instance() {
        return;
    }
    let Some(mut config) = load_config() else {
        return;
    };
    info!("watching for devices as {}", config.email);
    let mut failed_at: HashMap<String, std::time::Instant> = HashMap::new();
    loop {
        let udids = usb_devices().await;
        for udid in &udids {
            // A failure waits 30 minutes before trying again (e.g. device locked, not trusted).
            if failed_at.get(udid).is_some_and(|t| t.elapsed() < Duration::from_secs(1800)) {
                continue;
            }
            if !is_due(&config, udid) {
                continue;
            }
            match refresh_device(&mut config, udid).await {
                Ok(done) => {
                    failed_at.remove(udid);
                    if !done.is_empty() {
                        ui::notify(APP_NAME, &format!("已續簽：{}（7 天內有效）", done.join("、")));
                    }
                }
                Err(e) => {
                    error!("refresh {udid} failed: {e}");
                    failed_at.insert(udid.clone(), std::time::Instant::now());
                    ui::notify(APP_NAME, &format!("續簽失敗：{e}"));
                }
            }
        }
        let connected: HashSet<_> = udids.into_iter().collect();
        failed_at.retain(|udid, _| connected.contains(udid));
        tokio::time::sleep(POLL).await;
    }
}

async fn refresh_all_connected(config: &mut Config, force: bool) {
    let udids = usb_devices().await;
    if udids.is_empty() {
        ui::message(APP_NAME, "沒有偵測到 iPhone／iPad（USB，或已開啟 iTunes Wi-Fi 同步且在同一個網路）。".to_string());
        return;
    }
    for udid in udids {
        if !force && !is_due(config, &udid) {
            continue;
        }
        match refresh_device(config, &udid).await {
            Ok(done) => ui::message(APP_NAME, format!("完成：{}", if done.is_empty() { "沒有需要續簽的 App".into() } else { done.join("、") })),
            Err(e) => ui::message(APP_NAME, format!("失敗：{e}")),
        }
    }
}

fn is_due(config: &Config, udid: &str) -> bool {
    let Some(last) = config.last_refresh.get(udid) else { return true };
    let Ok(last) = chrono::DateTime::parse_from_rfc3339(last) else { return true };
    chrono::Utc::now().signed_duration_since(last.with_timezone(&chrono::Utc)) > REFRESH_AFTER
}

async fn usbmuxd() -> Result<UsbmuxdConnection, String> {
    UsbmuxdConnection::default()
        .await
        .map_err(|e| format!("連不到 Apple Mobile Device 服務（請確認已安裝 iTunes）：{e}"))
}

async fn usb_devices() -> Vec<String> {
    let Ok(mut mux) = usbmuxd().await else { return vec![] };
    let Ok(devices) = mux.get_devices().await else { return vec![] };
    // USB, and Wi-Fi too once "Sync with this iPad over Wi-Fi" is on in iTunes (one cable
    // connection to turn it on); a device seen both ways is listed once.
    let mut out: Vec<String> = Vec::new();
    for d in devices {
        if matches!(d.connection_type, Connection::Usb | Connection::Network(_)) && !out.contains(&d.udid) {
            out.push(d.udid);
        }
    }
    out
}

async fn provider_for(udid: &str) -> Result<UsbmuxdProvider, String> {
    let mut mux = usbmuxd().await?;
    // Prefer the cable when the device is reachable both ways.
    let devices = mux.get_devices().await.map_err(|e| format!("找不到裝置：{e}"))?;
    let device = devices
        .iter()
        .filter(|d| d.udid == udid)
        .min_by_key(|d| if matches!(d.connection_type, Connection::Usb) { 0 } else { 1 })
        .cloned()
        .ok_or("找不到裝置")?;
    let addr = UsbmuxdAddr::from_env_var().map_err(|e| e.to_string())?;
    Ok(device.to_provider(addr, "iloader"))
}

/// What to reinstall, from the apps on the device: (label, kind, bundle id, version).
#[derive(Debug, Clone, PartialEq)]
enum Target {
    LiveContainer { nightly: bool },
    SideStore { nightly: bool },
    BitChord,
}

async fn targets(provider: &UsbmuxdProvider, channel: &str) -> Result<Vec<(Target, String)>, String> {
    let mut proxy = InstallationProxyClient::connect(provider)
        .await
        .map_err(|e| format!("無法讀取 iPad 上的 App：{e}"))?;
    let apps = proxy
        .get_apps(Some("User"), None)
        .await
        .map_err(|e| format!("無法讀取 iPad 上的 App：{e}"))?;
    let mut out = Vec::new();
    for (bundle_id, app) in apps {
        let dict = app.as_dictionary();
        let name = dict
            .and_then(|d| d.get("CFBundleDisplayName"))
            .and_then(|v| v.as_string())
            .unwrap_or_default()
            .to_string();
        let version = dict
            .and_then(|d| d.get("CFBundleShortVersionString"))
            .and_then(|v| v.as_string())
            .unwrap_or_default()
            .to_lowercase();
        let nightly = match channel {
            "nightly" => true,
            "stable" => false,
            _ => version.contains("nightly") || version.contains("beta") || version.contains('-'),
        };
        if name == "LiveContainer" {
            out.push((Target::LiveContainer { nightly }, bundle_id));
        } else if name == "SideStore" {
            out.push((Target::SideStore { nightly }, bundle_id));
        } else if bundle_id.starts_with(BITCHORD_BUNDLE) {
            out.push((Target::BitChord, bundle_id));
        }
    }
    // LiveContainer first: it carries SideStore, and the pairing file goes into it.
    out.sort_by_key(|(t, _)| match t {
        Target::LiveContainer { .. } => 0,
        Target::SideStore { .. } => 1,
        Target::BitChord => 2,
    });
    Ok(out)
}

fn label(target: &Target) -> &'static str {
    match target {
        Target::LiveContainer { .. } => "LiveContainer + SideStore",
        Target::SideStore { .. } => "SideStore",
        Target::BitChord => "BitChord+",
    }
}

async fn ipa_url(target: &Target) -> Result<String, String> {
    Ok(match target {
        Target::LiveContainer { nightly: true } => "https://github.com/LiveContainer/LiveContainer/releases/download/nightly/LiveContainer+SideStore.ipa".into(),
        Target::LiveContainer { nightly: false } => "https://github.com/LiveContainer/LiveContainer/releases/latest/download/LiveContainer+SideStore.ipa".into(),
        Target::SideStore { nightly: true } => "https://github.com/SideStore/SideStore/releases/download/nightly/SideStore.ipa".into(),
        Target::SideStore { nightly: false } => "https://github.com/SideStore/SideStore/releases/latest/download/SideStore.ipa".into(),
        Target::BitChord => {
            let text = reqwest::get(BITCHORD_SOURCE)
                .await
                .map_err(|e| e.to_string())?
                .text()
                .await
                .map_err(|e| e.to_string())?;
            let json: serde_json::Value = serde_json::from_str(&text).map_err(|e| e.to_string())?;
            json["apps"][0]["versions"][0]["downloadURL"]
                .as_str()
                .ok_or("BitChord+ 軟體源格式不對")?
                .to_string()
        }
    })
}

async fn download(url: &str, dest: &PathBuf) -> Result<(), String> {
    let response = reqwest::get(url).await.map_err(|e| format!("下載失敗：{e}"))?;
    if !response.status().is_success() {
        return Err(format!("下載失敗：HTTP {}", response.status()));
    }
    let bytes = response.bytes().await.map_err(|e| format!("下載失敗：{e}"))?;
    tokio::fs::write(dest, &bytes).await.map_err(|e| format!("寫入失敗：{e}"))
}

/// Re-signs and reinstalls what needs it on one device; the names of what was done.
async fn refresh_device(config: &mut Config, udid: &str) -> Result<Vec<String>, String> {
    let provider = provider_for(udid).await?;
    let found = targets(&provider, &config.channel).await?;
    if found.is_empty() {
        info!("{udid}: nothing of ours installed");
        config.last_refresh.insert(udid.to_string(), chrono::Utc::now().to_rfc3339());
        save_config(config);
        return Ok(vec![]);
    }
    ui::notify(APP_NAME, &format!("偵測到 iPad，開始續簽：{}", found.iter().map(|(t, _)| label(t)).collect::<Vec<_>>().join("、")));

    let mut mux = usbmuxd().await?;
    let pairing = pairing::pairing_file(udid, &provider, &mut mux).await?;
    let mut loader = login(config).await?;

    let mut done = Vec::new();
    for (target, bundle_id) in &found {
        let url = ipa_url(target).await?;
        let dest = std::env::temp_dir().join(format!("bcr-{}.ipa", label(target).replace([' ', '+'], "")));
        info!("{}: downloading {url}", label(target));
        download(&url, &dest).await?;
        info!("{}: signing and installing", label(target));
        loader
            .install_app(
                &provider,
                dest.clone(),
                true,
                None::<fn(f32) -> std::future::Ready<()>>,
                Some(&pairing),
            )
            .await
            .map_err(|e| format!("{} 安裝失敗：{}", label(target), short(&e.to_string())))?;
        let _ = tokio::fs::remove_file(&dest).await;
        match target {
            Target::LiveContainer { .. } => {
                pairing::place_file(&pairing, &provider, bundle_id, "SideStore/Documents/ALTPairingFile.mobiledevicepairing").await?;
            }
            Target::SideStore { .. } => {
                pairing::place_file(&pairing, &provider, bundle_id, "ALTPairingFile.mobiledevicepairing;PairingFile_RemoteRP.plist;PairingFile_Lockdown.plist").await?;
            }
            Target::BitChord => {}
        }
        done.push(label(target).to_string());
    }
    config.last_refresh.insert(udid.to_string(), chrono::Utc::now().to_rfc3339());
    save_config(config);
    Ok(done)
}

fn short(message: &str) -> String {
    let line = message.lines().find(|l| !l.trim().is_empty()).unwrap_or(message);
    line.chars().take(200).collect()
}

fn storage() -> Box<dyn SideloadingStorage> {
    Box::new(KeyringStorage::new(KEYRING_SERVICE.to_string()))
}

async fn login(config: &Config) -> Result<Loader, String> {
    let email = config.email.to_lowercase();
    let password = keyring::Entry::new(KEYRING_SERVICE, &email)
        .and_then(|e| e.get_password())
        .map_err(|_| "找不到 Apple ID 密碼，請重新執行一次設定（雙擊程式）".to_string())?;
    let server = if config.anisette_server.is_empty() { DEFAULT_ANISETTE.to_string() } else { config.anisette_server.clone() };
    let anisette_url = if server.starts_with("http") { server } else { format!("https://{server}") };

    let tfa = move |params: TwoFactorCallbackParams| {
        async move {
            let mut prompt = String::from("Apple 需要雙重認證碼。\n請輸入 6 位數驗證碼");
            let can_sms = !params.numbers.is_empty();
            if can_sms {
                prompt.push_str("，或輸入 sms 改用簡訊傳到你的電話");
            }
            prompt.push('。');
            if let Some(err) = &params.last_error {
                prompt.push_str(&format!("\n（上一次：{err}）"));
            }
            let answer = tokio::task::spawn_blocking(move || ui::ask(APP_NAME, &prompt, "", false))
                .await
                .ok()
                .flatten();
            let Some(answer) = answer else { return Ok(TwoFactorCallbackResponse::Abort) };
            let answer = answer.trim().to_string();
            if can_sms && answer.eq_ignore_ascii_case("sms") {
                let id = params.selected_number_id.or_else(|| params.numbers.first().map(|n| n.id)).unwrap_or(1);
                return Ok(TwoFactorCallbackResponse::SendSms(id));
            }
            Ok(TwoFactorCallbackResponse::SubmitCode(answer))
        }
        .boxed()
    };

    let mut account: AppleAccount = AppleAccount::builder(&email)
        .anisette_provider(
            RemoteV3AnisetteProvider::default_provider()
                .map_err(|e| e.to_string())?
                .set_serial_number("0".to_string())
                .set_storage(storage())
                .set_client_info_override(Some(AnisetteClientInfo {
                    client_info: "<MacBookPro17,1> <Mac OS X;27.2.1;26B131> <com.apple.AuthKit/1 (com.apple.akd/1.0)>".to_string(),
                    user_agent: "akd/1.0 CFNetwork/3896.200.61 Darwin/27.2.0".to_string(),
                }))
                .set_url(&anisette_url),
        )
        .login(&password, Box::new(tfa))
        .await
        .map_err(|e| format!("Apple ID 登入失敗：{}", short(&e.to_string())))?;

    let session = DeveloperSession::from_account(&mut account)
        .await
        .map_err(|e| format!("開發者帳號連線失敗：{}", short(&e.to_string())))?;

    Ok(SideloaderBuilder::new(session, email)
        .machine_name("iloader".into())
        .storage(storage())
        .extensions_behavior(ExtensionsBehaviorSelection::Fixed(ExtensionsBehavior::ReuseMain))
        // Never revoke certificates on its own: that would break apps signed elsewhere.
        .max_certs_behavior(MaxCertsBehavior::Error)
        .build())
}
