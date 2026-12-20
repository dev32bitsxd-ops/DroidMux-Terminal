# DroidMux Terminal

Terminal Android bergaya Windows di atas terminal sungguhan.

- **Command Prompt** dan **PowerShell (dasar)**: `dir`, `cd`, `copy`, `del`, `type`, `Get-ChildItem`, dst. `C:\` = penyimpanan HP, `D:\` = folder rumah DroidMux.
- `del`, `rmdir`, `Remove-Item` memindahkan ke **Tempat Sampah** (bisa dipulihkan), bukan menghapus permanen.
- Perintah yang tidak dikenal (python, nano, ping, ...) dijalankan oleh shell Android pada terminal sungguhan (PTY).
- Sesi **Linux (sh Android)** untuk shell biasa. Alpine lewat proot menyusul di build 2.
- Sidebar: sesi, Sesi Baru, Keyboard, Tempat Sampah, Linux (Alpine), Pengaturan (termasuk Log diagnostik).

Nama paket: `com.droidmux.id`. Build lewat GitHub Actions; APK ada di halaman Releases.

## Lisensi

Berbasis `terminal-emulator` dan `terminal-view` dari [Termux](https://github.com/termux/termux-app) v0.118.0 (GPLv3, lihat `TERMUX-LICENSE.md`).
Perubahan: `VirtualShell` dan `PtyProcess` ditambahkan, `TerminalSession` bisa digerakkan oleh shell Java.
Seluruh proyek ini dirilis di bawah GPLv3.

> `droidmux-debug.keystore` adalah kunci debug publik agar tiap build bisa dipasang menimpa build sebelumnya. Jangan dipakai untuk rilis resmi.
