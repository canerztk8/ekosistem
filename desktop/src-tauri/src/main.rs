// Windows'da konsol penceresi gösterme; hataları günlüğe yaz.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

fn main() {
    ekosistem_app_lib::run();
}
