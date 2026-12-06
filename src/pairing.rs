// Pairing file for SideStore, as iloader builds it (iloader src-tauri/src/pairing.rs, MIT,
// Copyright (c) 2025 nab138): the lockdown pair record plus, on iOS 17.4+, the RemotePairing
// record iloader cached in the keyring. Reusing iloader's cached record (same keyring entries)
// means no new pairing prompt on the device.

use idevice::{
    IdeviceService,
    afc::{AfcClient, opcode::AfcFopenMode},
    house_arrest::HouseArrestClient,
    lockdown::LockdownClient,
    provider::IdeviceProvider,
    remote_pairing::{RemotePairingLockdownService, RpPairingFile},
    usbmuxd::UsbmuxdConnection,
};
use isideload::util::storage::SideloadingStorage;
use plist_macro::{plist, plist_to_xml_bytes};
use tracing::{info, warn};

use crate::storage;

async fn lockdown_plist(
    udid: &str,
    provider: &dyn IdeviceProvider,
    usbmuxd: &mut UsbmuxdConnection,
) -> Result<(plist::Value, String), String> {
    let mut record = usbmuxd
        .get_pair_record(udid)
        .await
        .map_err(|e| format!("iPad 還沒信任這台電腦（請解鎖 iPad 並按「信任」）：{e}"))?;
    record.udid = Some(udid.to_string());

    let mut lockdown = LockdownClient::connect(provider)
        .await
        .map_err(|e| format!("連不到 iPad：{e}"))?;
    lockdown
        .start_session(&record)
        .await
        .map_err(|e| format!("iPad 連線被拒（請解鎖 iPad）：{e}"))?;
    let version = lockdown
        .get_value(Some("ProductVersion"), None)
        .await
        .ok()
        .and_then(|v| v.as_string().map(str::to_string))
        .unwrap_or_default();
    let is_tv = lockdown
        .get_value(Some("ProductType"), None)
        .await
        .ok()
        .and_then(|v| v.as_string().map(str::to_string))
        .is_some_and(|t| t.starts_with("AppleTV"));
    if !is_tv {
        let _ = lockdown
            .set_value("EnableWifiDebugging", true.into(), Some("com.apple.mobile.wireless_lockdown"))
            .await;
    }
    let bytes = record.serialize().map_err(|e| format!("配對資料錯誤：{e}"))?;
    let value = plist::Value::from_reader_xml(std::io::Cursor::new(bytes)).map_err(|e| format!("配對資料錯誤：{e}"))?;
    Ok((value, version))
}

fn below(version: &str, major: u32, minor: u32) -> bool {
    let mut parts = version.split('.').map(|p| p.chars().take_while(|c| c.is_ascii_digit()).collect::<String>().parse::<u32>().unwrap_or(0));
    (parts.next().unwrap_or(0), parts.next().unwrap_or(0)) < (major, minor)
}

fn host_label(store: &dyn SideloadingStorage, udid: &str) -> String {
    let key = format!("host_label_{udid}");
    if let Ok(Some(value)) = store.retrieve_data(&key) {
        if let Ok(text) = String::from_utf8(value) {
            return text;
        }
    }
    let id = uuid::Uuid::new_v4().simple().to_string();
    let label = format!("iloader-{}", &id[..6]);
    let _ = store.store_data(&key, label.as_bytes());
    label
}

async fn rppairing(udid: &str, provider: &dyn IdeviceProvider) -> Result<plist::Value, String> {
    let store = storage();
    let key = format!("rppairing1.1_file_{udid}");
    if let Ok(Some(cached)) = store.retrieve_data(&key) {
        match plist::Value::from_reader_xml(std::io::Cursor::new(&cached)) {
            Ok(value) => return Ok(value),
            Err(e) => warn!("cached RPPairing invalid, regenerating: {e}"),
        }
    }
    info!("generating RPPairing for {udid}");
    let hostname = host_label(store.as_ref(), udid);
    let service = RemotePairingLockdownService::connect(provider)
        .await
        .map_err(|e| format!("無法建立遠端配對：{e}"))?;
    let mut client = service.into_client(&hostname).map_err(|e| format!("無法建立遠端配對：{e:?}"))?;
    let mut file = RpPairingFile::generate(&hostname);
    client
        .connect(&mut file, async || "000000".to_string())
        .await
        .map_err(|e| format!("無法建立遠端配對：{e}"))?;
    let bytes = file.to_bytes();
    let _ = store.store_data(&key, &bytes);
    plist::Value::from_reader_xml(std::io::Cursor::new(&bytes)).map_err(|e| format!("配對資料錯誤：{e}"))
}

pub async fn pairing_file(
    udid: &str,
    provider: &dyn IdeviceProvider,
    usbmuxd: &mut UsbmuxdConnection,
) -> Result<Vec<u8>, String> {
    let (lockdown, version) = lockdown_plist(udid, provider, usbmuxd).await?;
    if below(&version, 17, 4) {
        let dict = lockdown.as_dictionary().cloned().ok_or("配對資料錯誤")?;
        return Ok(plist_to_xml_bytes(&dict));
    }
    let rp = rppairing(udid, provider).await?;
    let combined = plist!(dict {
        :< lockdown,
        :< rp,
    });
    Ok(plist_to_xml_bytes(&combined))
}

pub async fn place_file(pairing: &[u8], provider: &dyn IdeviceProvider, bundle_id: &str, paths: &str) -> Result<(), String> {
    let house_arrest = HouseArrestClient::connect(provider)
        .await
        .map_err(|e| format!("無法放入配對檔：{e}"))?;
    let mut afc: AfcClient = house_arrest
        .vend_documents(bundle_id.to_string())
        .await
        .map_err(|e| format!("無法放入配對檔：{e}"))?;
    for path in paths.split(';').map(str::trim).filter(|s| !s.is_empty()) {
        let dir = path.rsplit_once('/').map(|x| x.0).unwrap_or("");
        let _ = afc.mk_dir(format!("/Documents/{dir}")).await;
        let mut file = afc
            .open(format!("/Documents/{path}"), AfcFopenMode::Wr)
            .await
            .map_err(|e| format!("無法放入配對檔：{e}"))?;
        file.write_entire(pairing).await.map_err(|e| format!("無法放入配對檔：{e}"))?;
        file.close().await.map_err(|e| format!("無法放入配對檔：{e}"))?;
    }
    Ok(())
}
