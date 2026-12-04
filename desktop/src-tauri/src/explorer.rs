//! Dosya Gezgini entegrasyonu: dosyaların sağ tık menüsünde "Ekosistem ile gönder" ve
//! "Gönder" (Send To) menüsünde "Ekosistem". İkisi de yalnızca geçerli kullanıcıya, yönetici
//! izni olmadan kaydedilir (`HKCU\Software\Classes` ve `%APPDATA%\Microsoft\Windows\SendTo`).
//!
//! Gezgin seçili dosyaları programa komut satırından verir: sağ tık fiili dosya başına bir kez
//! çalışır (`--send "<dosya>"`), "Gönder" kısayolu ise tüm dosyaları tek komut satırına ekler.
//! İki durum da tek örnek mantığıyla (`lib.rs`) tek listede birleşir.
//!
//! Windows 11'in yeni sağ tık menüsü yalnızca paketli (MSIX) uygulamaların fiillerini gösterir;
//! bu girdi "Daha fazla seçenekleri göster" (Shift+F10) altındaki klasik menüdedir.

use std::io;
use std::path::{Path, PathBuf};
use winreg::enums::{HKEY_CURRENT_USER, KEY_READ, KEY_WRITE};
use winreg::RegKey;

/// `*\shell` altındaki fiilin adı ve "Gönder" kısayolunun dosya adı.
const VERB: &str = "Ekosistem";

/// Sağ tık menüsünde görünen ad.
pub fn menu_label(lang: &str) -> &'static str {
    if lang == "tr" {
        "Ekosistem ile gönder"
    } else {
        "Send with Ekosistem"
    }
}

/// Gezgin'in çalıştıracağı komut satırı; `%1` seçili dosyanın yoludur.
fn command_line(exe: &Path) -> String {
    format!("\"{}\" --send \"%1\"", exe.display())
}

/// PowerShell tek tırnaklı dizesi (içindeki tırnak iki kez yazılır).
fn ps_quote(s: &str) -> String {
    format!("'{}'", s.replace('\'', "''"))
}

/// Geçerli kullanıcı için kaydı istenen duruma getirir. Her açılışta çağrılabilir: kayıt
/// güncelse yalnızca kısayolun varlığı denetlenir.
pub fn apply(enabled: bool, lang: &str, exe: &Path) -> io::Result<()> {
    let (classes, _) = RegKey::predef(HKEY_CURRENT_USER)
        .create_subkey_with_flags(r"Software\Classes", KEY_READ | KEY_WRITE)?;
    let link = send_to_shortcut();
    if !enabled {
        unregister(&classes)?;
        return match link {
            Some(link) if link.exists() => std::fs::remove_file(link),
            _ => Ok(()),
        };
    }
    let current = is_current(&classes, exe, lang);
    register(&classes, exe, lang)?;
    if current && link.as_ref().is_some_and(|l| l.exists()) {
        return Ok(());
    }
    match link {
        Some(link) => create_shortcut(&link, exe),
        None => Ok(()),
    }
}

/// "Gönder" menüsündeki kısayolun yolu; Roaming uygulama verisi bilinmiyorsa None.
pub fn send_to_shortcut() -> Option<PathBuf> {
    dirs::data_dir().map(|d| d.join(r"Microsoft\Windows\SendTo").join(format!("{VERB}.lnk")))
}

/// Kayıt istenen komut ve adla uyuşuyor mu (exe yolu ya da dil değişmişse yeniden yazılır).
fn is_current(classes: &RegKey, exe: &Path, lang: &str) -> bool {
    let Ok(verb) = classes.open_subkey_with_flags(format!(r"*\shell\{VERB}"), KEY_READ) else {
        return false;
    };
    let label: Result<String, _> = verb.get_value("");
    let command: Result<String, _> = verb
        .open_subkey_with_flags("command", KEY_READ)
        .and_then(|c| c.get_value(""));
    label.ok().as_deref() == Some(menu_label(lang)) && command.ok().as_deref() == Some(command_line(exe).as_str())
}

/// Tüm dosyalar (`*`) için sağ tık fiilini yazar. Klasörler için yazılmaz: aktarım yalnızca
/// dosya gönderir.
fn register(classes: &RegKey, exe: &Path, lang: &str) -> io::Result<()> {
    let (verb, _) = classes.create_subkey_with_flags(format!(r"*\shell\{VERB}"), KEY_WRITE)?;
    verb.set_value("", &menu_label(lang))?;
    verb.set_value("Icon", &format!("\"{}\",0", exe.display()))?;
    let (command, _) = verb.create_subkey_with_flags("command", KEY_WRITE)?;
    command.set_value("", &command_line(exe))?;
    Ok(())
}

/// Fiili kaldırır; zaten yoksa hiçbir şey yapmaz.
fn unregister(classes: &RegKey) -> io::Result<()> {
    match classes.delete_subkey_all(format!(r"*\shell\{VERB}")) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        result => result,
    }
}

/// Kısayolu Windows'un kendi bileşeniyle (WScript.Shell) yazar; hedefte doğrudan program
/// durur, seçili dosyalar Gezgin tarafından komut satırının sonuna eklenir.
fn create_shortcut(link: &Path, exe: &Path) -> io::Result<()> {
    if let Some(dir) = link.parent() {
        std::fs::create_dir_all(dir)?;
    }
    let working_dir = exe.parent().unwrap_or_else(|| Path::new(r"C:\"));
    let script = format!(
        "$ws = New-Object -ComObject WScript.Shell;\n\
         $lnk = $ws.CreateShortcut({link});\n\
         $lnk.TargetPath = {exe};\n\
         $lnk.WorkingDirectory = {dir};\n\
         $lnk.IconLocation = {icon};\n\
         $lnk.Save();\n",
        link = ps_quote(&link.to_string_lossy()),
        exe = ps_quote(&exe.to_string_lossy()),
        dir = ps_quote(&working_dir.to_string_lossy()),
        icon = ps_quote(&format!("{},0", exe.display())),
    );
    let out = crate::run_powershell(&script)?;
    if out.status.success() {
        Ok(())
    } else {
        Err(io::Error::other(String::from_utf8_lossy(&out.stderr).trim().to_string()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Fiil, geçici bir anahtar altında (`HKCU\Software\EkosistemTests\<rastgele>\Classes`)
    /// denenir; gerçek `Software\Classes` dokunulmaz.
    struct TempClasses {
        parent: RegKey,
        name: String,
        classes: RegKey,
    }

    impl TempClasses {
        fn new() -> Self {
            let (parent, _) = RegKey::predef(HKEY_CURRENT_USER)
                .create_subkey_with_flags(r"Software\EkosistemTests", KEY_READ | KEY_WRITE)
                .unwrap();
            let name = uuid::Uuid::new_v4().simple().to_string();
            let (classes, _) = parent.create_subkey_with_flags(&name, KEY_READ | KEY_WRITE).unwrap();
            Self { parent, name, classes }
        }
    }

    impl Drop for TempClasses {
        fn drop(&mut self) {
            let _ = self.parent.delete_subkey_all(&self.name);
            let _ = RegKey::predef(HKEY_CURRENT_USER).delete_subkey(r"Software\EkosistemTests");
        }
    }

    const EXE: &str = r"C:\Users\Caner\AppData\Local\Ekosistem\ekosistem-app.exe";
    const OTHER_EXE: &str = r"D:\Apps\Ekosistem.exe";

    #[test]
    fn command_line_quotes_the_program_and_the_placeholder() {
        assert_eq!(
            command_line(Path::new(EXE)),
            r#""C:\Users\Caner\AppData\Local\Ekosistem\ekosistem-app.exe" --send "%1""#
        );
    }

    #[test]
    fn menu_label_follows_the_language() {
        assert_eq!(menu_label("tr"), "Ekosistem ile gönder");
        assert_eq!(menu_label("en"), "Send with Ekosistem");
        assert_eq!(menu_label(""), "Send with Ekosistem");
    }

    #[test]
    fn registers_the_verb_for_all_files() {
        let tmp = TempClasses::new();
        register(&tmp.classes, Path::new(EXE), "en").unwrap();
        let verb = tmp.classes.open_subkey_with_flags(r"*\shell\Ekosistem", KEY_READ).unwrap();
        let label: String = verb.get_value("").unwrap();
        let icon: String = verb.get_value("Icon").unwrap();
        let command: String = verb.open_subkey_with_flags("command", KEY_READ).unwrap().get_value("").unwrap();
        assert_eq!(label, "Send with Ekosistem");
        assert_eq!(icon, r#""C:\Users\Caner\AppData\Local\Ekosistem\ekosistem-app.exe",0"#);
        assert_eq!(command, command_line(Path::new(EXE)));
        assert!(is_current(&tmp.classes, Path::new(EXE), "en"));
    }

    #[test]
    fn rewrites_when_the_language_or_the_program_path_changes() {
        let tmp = TempClasses::new();
        assert!(!is_current(&tmp.classes, Path::new(EXE), "en"));
        register(&tmp.classes, Path::new(EXE), "en").unwrap();
        assert!(!is_current(&tmp.classes, Path::new(EXE), "tr"));
        assert!(!is_current(&tmp.classes, Path::new(OTHER_EXE), "en"));
        register(&tmp.classes, Path::new(OTHER_EXE), "tr").unwrap();
        let verb = tmp.classes.open_subkey_with_flags(r"*\shell\Ekosistem", KEY_READ).unwrap();
        let label: String = verb.get_value("").unwrap();
        assert_eq!(label, "Ekosistem ile gönder");
        assert!(is_current(&tmp.classes, Path::new(OTHER_EXE), "tr"));
        assert!(!is_current(&tmp.classes, Path::new(EXE), "en"));
    }

    #[test]
    fn unregister_removes_the_verb_and_is_idempotent() {
        let tmp = TempClasses::new();
        unregister(&tmp.classes).unwrap();
        register(&tmp.classes, Path::new(EXE), "en").unwrap();
        unregister(&tmp.classes).unwrap();
        let opened = tmp.classes.open_subkey_with_flags(r"*\shell\Ekosistem", KEY_READ);
        assert_eq!(opened.err().map(|e| e.kind()), Some(io::ErrorKind::NotFound));
        unregister(&tmp.classes).unwrap();
    }

    #[test]
    fn powershell_strings_are_single_quoted() {
        assert_eq!(ps_quote(r"C:\A B\app.exe"), r"'C:\A B\app.exe'");
        assert_eq!(ps_quote("it's"), "'it''s'");
    }

    /// Gerçek kısayol yazımını geçici bir klasörde dener; hedefi Windows'un kendi bileşeniyle
    /// geri okunur. Modül yalnızca Windows'ta derlendiği için PowerShell her zaman vardır.
    #[test]
    fn creates_a_shortcut_that_points_to_the_program() {
        let dir = std::env::temp_dir().join(format!("ekosistem-shortcut-{}", uuid::Uuid::new_v4().simple()));
        let link = dir.join("Ekosistem.lnk");
        let exe = std::env::current_exe().unwrap();
        let created = create_shortcut(&link, &exe);
        let target = created.as_ref().ok().and_then(|_| {
            let script = format!(
                "$s = (New-Object -ComObject WScript.Shell).CreateShortcut({}); \
                 [Console]::OutputEncoding = [System.Text.Encoding]::UTF8; \
                 Write-Output $s.TargetPath",
                ps_quote(&link.to_string_lossy())
            );
            crate::run_powershell(&script)
                .ok()
                .map(|out| String::from_utf8_lossy(&out.stdout).trim().to_string())
        });
        let _ = std::fs::remove_dir_all(&dir);
        created.expect("kısayol yazılamadı");
        assert_eq!(target.as_deref(), Some(exe.to_string_lossy().as_ref()));
    }
}
