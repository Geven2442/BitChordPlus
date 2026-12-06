// Small dialogs and notifications. On Windows they are PowerShell + Windows Forms (no extra
// runtime to install); elsewhere (only used for testing) plain stdin/stdout.

use std::path::PathBuf;

#[cfg(windows)]
fn powershell(script: &str, envs: &[(&str, &str)], wait: bool) -> Option<String> {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let prelude = "[Console]::OutputEncoding=[Text.Encoding]::UTF8;Add-Type -AssemblyName System.Windows.Forms;Add-Type -AssemblyName System.Drawing;[System.Windows.Forms.Application]::EnableVisualStyles();";
    let mut command = std::process::Command::new("powershell.exe");
    command
        .args(["-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command"])
        .arg(format!("{prelude}{script}"))
        .creation_flags(CREATE_NO_WINDOW);
    for (k, v) in envs {
        command.env(k, v);
    }
    if !wait {
        let _ = command.spawn();
        return None;
    }
    let output = command.output().ok()?;
    if !output.status.success() {
        return None;
    }
    Some(String::from_utf8_lossy(&output.stdout).trim_end_matches(['\r', '\n']).to_string())
}

/// A text box dialog; None when cancelled.
pub fn ask(title: &str, prompt: &str, initial: &str, secret: bool) -> Option<String> {
    #[cfg(windows)]
    {
        let script = r#"
$f=New-Object Windows.Forms.Form;$f.Text=$env:BCR_TITLE;$f.Width=460;$f.Height=230;$f.StartPosition='CenterScreen';$f.TopMost=$true;$f.FormBorderStyle='FixedDialog';$f.MaximizeBox=$false;$f.MinimizeBox=$false;$f.Font=New-Object Drawing.Font('Microsoft JhengHei UI',10)
$l=New-Object Windows.Forms.Label;$l.Text=$env:BCR_PROMPT;$l.Left=14;$l.Top=12;$l.Width=420;$l.Height=72;$f.Controls.Add($l)
$t=New-Object Windows.Forms.TextBox;$t.Left=14;$t.Top=90;$t.Width=416;$t.Text=$env:BCR_INITIAL;if($env:BCR_SECRET -eq '1'){$t.UseSystemPasswordChar=$true};$f.Controls.Add($t)
$o=New-Object Windows.Forms.Button;$o.Text='確定';$o.Left=250;$o.Top=130;$o.Width=85;$o.DialogResult='OK';$f.Controls.Add($o);$f.AcceptButton=$o
$c=New-Object Windows.Forms.Button;$c.Text='取消';$c.Left=345;$c.Top=130;$c.Width=85;$c.DialogResult='Cancel';$f.Controls.Add($c);$f.CancelButton=$c
$f.Add_Shown({$f.Activate();$t.Focus()})
if($f.ShowDialog() -eq 'OK'){Write-Output $t.Text;exit 0}else{exit 1}
"#;
        powershell(
            script,
            &[("BCR_TITLE", title), ("BCR_PROMPT", prompt), ("BCR_INITIAL", initial), ("BCR_SECRET", if secret { "1" } else { "0" })],
            true,
        )
    }
    #[cfg(not(windows))]
    {
        let _ = (title, initial, secret);
        println!("{prompt}");
        let mut line = String::new();
        std::io::stdin().read_line(&mut line).ok()?;
        Some(line.trim().to_string())
    }
}

/// A message box that waits for OK.
pub fn message(title: &str, text: String) {
    #[cfg(windows)]
    {
        powershell(
            "[void][System.Windows.Forms.MessageBox]::Show($env:BCR_TEXT,$env:BCR_TITLE)",
            &[("BCR_TITLE", title), ("BCR_TEXT", &text)],
            true,
        );
    }
    #[cfg(not(windows))]
    println!("[{title}] {text}");
}

/// A notification balloon near the clock; doesn't wait.
pub fn notify(title: &str, text: &str) {
    tracing::info!("notify: {text}");
    #[cfg(windows)]
    {
        let script = r#"
$n=New-Object Windows.Forms.NotifyIcon;$n.Icon=[Drawing.SystemIcons]::Information;$n.Visible=$true;$n.BalloonTipTitle=$env:BCR_TITLE;$n.BalloonTipText=$env:BCR_TEXT;$n.ShowBalloonTip(8000);Start-Sleep -Seconds 9;$n.Dispose()
"#;
        powershell(script, &[("BCR_TITLE", title), ("BCR_TEXT", text)], false);
    }
    #[cfg(not(windows))]
    println!("[{title}] {text}");
}

/// Only one background copy: holds a local port for the life of the process.
pub fn single_instance() -> bool {
    match std::net::TcpListener::bind(("127.0.0.1", 47_317)) {
        Ok(listener) => {
            Box::leak(Box::new(listener));
            true
        }
        Err(_) => false,
    }
}

/// Copies this program to %LOCALAPPDATA%\BitChordRefresher and starts it at logon (HKCU Run,
/// no administrator needed). Returns the installed path.
pub fn install_and_register_autostart() -> Result<PathBuf, String> {
    let current = std::env::current_exe().map_err(|e| e.to_string())?;
    let dir = crate::data_dir();
    std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    let target = dir.join(if cfg!(windows) { "BitChordRefresher.exe" } else { "BitChordRefresher" });
    if current != target {
        // A running background copy holds the file: ask it to stop first.
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            let _ = std::process::Command::new("taskkill")
                .args(["/F", "/IM", "BitChordRefresher.exe", "/FI"])
                .arg(format!("PID ne {}", std::process::id()))
                .creation_flags(0x0800_0000)
                .output();
            std::thread::sleep(std::time::Duration::from_millis(800));
        }
        std::fs::copy(&current, &target).map_err(|e| format!("複製程式失敗：{e}"))?;
    }
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        let status = std::process::Command::new("reg")
            .args(["add", r"HKCU\Software\Microsoft\Windows\CurrentVersion\Run", "/v", "BitChordRefresher", "/t", "REG_SZ", "/f", "/d"])
            .arg(format!("\"{}\" watch", target.display()))
            .creation_flags(0x0800_0000)
            .status()
            .map_err(|e| e.to_string())?;
        if !status.success() {
            return Err("寫入開機啟動失敗".into());
        }
    }
    Ok(target)
}

pub fn unregister_autostart() {
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        let _ = std::process::Command::new("reg")
            .args(["delete", r"HKCU\Software\Microsoft\Windows\CurrentVersion\Run", "/v", "BitChordRefresher", "/f"])
            .creation_flags(0x0800_0000)
            .status();
        let _ = std::process::Command::new("taskkill")
            .args(["/F", "/IM", "BitChordRefresher.exe", "/FI"])
            .arg(format!("PID ne {}", std::process::id()))
            .creation_flags(0x0800_0000)
            .output();
    }
}
