package com.droidmux.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Translations. English is built in and is always the fallback. Other languages are JSON files
 * ({"code": "id", "name": "Indonesian", "strings": {"key": "text"}}) installed with droidmux-setup-lang.
 */
final class I18n {
    static final class Lang {
        String code;
        String name;
    }

    private static final Map<String, String> EN = new LinkedHashMap<>();
    private static Map<String, String> cur = Collections.emptyMap();
    private static String code = "en";
    private static File dir;
    /** Optional second place for language files: Android/data/com.droidmux.id/files/lang (read only). */
    private static File extDir;
    private static SharedPreferences sp;

    private static void e(String k, String v) {
        EN.put(k, v);
    }

    static {
        e("common.ok", "OK");
        e("common.close", "Close");
        e("common.cancel", "Cancel");
        e("common.cancelled", "Cancelled.");

        e("app.permission.title", "File access permission");
        e("app.permission.message", "DroidMux needs all-files access so C:\\ can read and write phone storage and the Trash can work. You can revoke it any time in Android settings.");
        e("app.permission.grant", "Grant");
        e("app.permission.later", "Later");

        e("side.new_session", "New Session");
        e("side.keyboard", "Keyboard");
        e("side.trash", "Trash");
        e("side.windows", "Windows");
        e("set.window_auto", "Open full-screen programs (browsh, htop...) in a Window automatically");
        e("window.usage", "Usage: start <program> [arguments]   opens the program in its own Window session");
        e("window.run_usage", "Usage: run <program> [arguments]   runs it here even if it normally opens in a Window");
        e("window.opening", "Opening %s in a Window...");
        e("window.exit", "[Process exited with code %s. Press any key to close this Window.]");
        e("window.auto_usage", "Usage: droidmux-window auto [list | add <program> | remove <program> | on | off]");
        e("window.auto_list", "Programs that open in a Window automatically (%s): %s");
        e("window.auto_on", "Programs on the list now open in a Window.");
        e("window.auto_off", "Automatic Windows are off. Use start <program> to open one.");
        e("window.auto_added", "%s will open in a Window.");
        e("window.auto_removed", "%s will run in the current session again.");
        e("apk.help", "droidmux-apk: build simple Android apps on the phone (Java, no Gradle)\n"
                + "  droidmux-apk setup                 install the build tools (JDK, aapt, dx, zipalign, apksigner)\n"
                + "  droidmux-apk new <name> [--package com.example.name]   create a sample project\n"
                + "  droidmux-apk build [folder|name]   build and sign the app\n"
                + "  droidmux-apk clean <folder|name>   delete the project's build folder\n"
                + "  droidmux-apk list                  projects and built apps\n"
                + "Projects live in C:\\DroidMux\\apps, built apps in C:\\DroidMux\\apk. Add --distro <id> to pick a distro.");
        e("apk.no_distro", "The build tools need an apt-based Linux distro (Debian is recommended). Install one first (droidmux-setup-components).");
        e("apk.already", "The build tools are already installed in %s. Running setup again will repair or update them.");
        e("apk.setup_plan", "In %s: install the Android build tools (JDK, aapt, dx, zipalign, apksigner, android.jar). About %d MB.");
        e("apk.no_space", "Not enough free space: about %s needed, %s free. Nothing was changed.");
        e("apk.ask_setup", "Install now? [Y/n]: ");
        e("apk.setup_failed", "Setup did not finish. The list above shows which tool is missing; send it along with the diagnostic log.");
        e("apk.setup_done", "Ready. Next: droidmux-apk new hello   then   droidmux-apk build hello");
        e("apk.usage_new", "Usage: droidmux-apk new <name> [--package com.example.name]");
        e("apk.bad_name", "The name must start with a letter and may contain letters, digits, underscore and dash.");
        e("apk.bad_pkg", "The package name must look like com.example.myapp (lowercase, no Java keywords).");
        e("apk.exists", "%s already exists. Nothing was changed.");
        e("apk.created", "Created %s (package %s). Edit the Java file under src, then build it with: droidmux-apk build %s");
        e("apk.usage_build", "Usage: droidmux-apk build [folder|name]");
        e("apk.not_project", "No AndroidManifest.xml found there. Create a project with: droidmux-apk new <name>");
        e("apk.need_tools", "The build tools are not installed in any distro. Run: droidmux-apk setup");
        e("apk.building", "Building %s with the tools in %s...");
        e("apk.build_failed", "Build failed (exit %d). The messages above say why.");
        e("apk.built", "Built: %s (%s)");
        e("apk.install_hint", "To install it, open the file in your file manager. Android may ask once to allow installing apps from that file manager.");
        e("apk.usage_clean", "Usage: droidmux-apk clean <folder|name>");
        e("apk.cleaned", "Removed the build folder of %s.");
        e("apk.list_projects", "Projects in C:\\DroidMux\\apps:");
        e("apk.list_apks", "Built apps in C:\\DroidMux\\apk:");
        e("apk.list_none", "  (none yet)");
        e("compiler.help", "droidmux-compiler: install compilers and build source files inside Linux\n"
                + "  droidmux-compiler list                       show compilers and versions\n"
                + "  droidmux-compiler install <name...>          install (asks first)\n"
                + "  droidmux-compiler remove <name...>           remove (shows what goes, asks first)\n"
                + "  droidmux-compiler build <file> [-o name] [--run] [-- args]\n"
                + "Names: %s. Add --distro <id> to use another distro.\n"
                + "Supported source files: .c .cpp .cc .go .rs .java .py .js");
        e("compiler.header", "Compilers in %s:");
        e("compiler.row", "  %-7s %-24s %s");
        e("compiler.state_yes", "installed");
        e("compiler.state_no", "not installed");
        e("compiler.list_hint", "Install one with: droidmux-compiler install <name>");
        e("compiler.unknown", "Unknown compiler '%s'. Available: %s");
        e("compiler.usage_install", "Usage: droidmux-compiler install <name...>   (%s)");
        e("compiler.usage_remove", "Usage: droidmux-compiler remove <name...>   (%s)");
        e("compiler.usage_build", "Usage: droidmux-compiler build <file> [-o name] [--run] [-- args]");
        e("compiler.already", "%s is already installed.");
        e("compiler.not_installed", "%s is not installed.");
        e("compiler.plan", "In %s: install %s (packages: %s). About %d MB of downloads and disk.");
        e("compiler.no_space", "Not enough free space: about %s needed, %s free. Nothing was changed.");
        e("compiler.ask_install", "Install now? [Y/n]: ");
        e("compiler.ask_remove", "Remove these packages? [y/N]: ");
        e("compiler.cancelled", "Cancelled. Nothing was changed.");
        e("compiler.install_failed", "Install failed. Check your internet connection and try again.");
        e("compiler.installed", "Done. Installed: %s.");
        e("compiler.removed", "Done. Removed: %s.");
        e("compiler.sim_title", "Removing %s would remove these packages:");
        e("compiler.bad_out", "The output name may only contain letters, digits, dot, underscore and dash.");
        e("compiler.bad_ext", "Cannot build .%s files. Supported: %s");
        e("compiler.need", "This needs %s. Install it with: droidmux-compiler install %s");
        e("compiler.src_path", "The source file must be on the phone storage (C:\\).");
        e("compiler.build_start", "Building %s with %s...");
        e("compiler.build_failed", "Build failed (exit %d).");
        e("compiler.built", "Built: ~/bin/%s in Linux (a copy of programs is in C:\\DroidMux\\bin, but files on C:\\ cannot be run).");
        e("compiler.checked", "%s: no errors found.");
        e("compiler.run_hint", "Run it with --run, or from Linux: ~/bin/%s");
        e("compiler.running", "Running...");
        e("compiler.exited", "Program exited with code %d.");
        e("flash.help", "droidmux-flash: write disk images to USB flash drives and SD card readers (OTG)\n"
                + "  droidmux-flash list                          show attached USB drives\n"
                + "  droidmux-flash write <image> [--device N] [--no-verify] [--dry-run]\n"
                + "  droidmux-flash windows <windows.iso> [--device N] [--no-verify] [--dry-run]   UEFI Windows installer drive\n"
                + "  droidmux-flash verify <image> [--device N]   compare a drive with an image\n"
                + "  droidmux-flash restore <backup.bin> [--device N]\n"
                + "Images: .img .iso .img.gz .img.xz. Internal storage is never offered.\n"
                + "Every write first saves the first 16 MiB of the drive to C:\\DroidMux\\flash-backup and asks you to type the drive name.");
        e("flash.no_device", "No USB drive found. Connect it with an OTG adapter, enable OTG in the phone settings (Vivo: Settings > More settings > OTG), and make sure it is not busy.");
        e("flash.permission", "[%d] Android will ask for permission to use this drive. Tap OK in the dialog...");
        e("flash.denied", "[%d] Permission was not granted.");
        e("flash.open_failed", "[%d] Cannot open the drive: %s");
        e("flash.row", "  [%d] %s   USB %04x:%04x");
        e("flash.eject_hint", "Tip: eject the drive in Android's file manager first, otherwise it may be busy.");
        e("flash.pick", "Which drive? (number, Enter to cancel): ");
        e("flash.bad_pick", "That is not one of the listed drives.");
        e("flash.bad_device_no", "There is no USB drive number %d.");
        e("flash.usage_write", "Usage: droidmux-flash write <image> [--device N] [--no-verify] [--dry-run]");
        e("flash.usage_verify", "Usage: droidmux-flash verify <image> [--device N]");
        e("flash.usage_restore", "Usage: droidmux-flash restore <backup.bin> [--device N]");
        e("flash.not_found", "File not found: %s");
        e("flash.zip", ".zip is not supported. Extract the image first (.img, .iso, .img.gz and .img.xz are supported).");
        e("flash.empty_image", "The image is empty.");
        e("flash.too_big", "The image (%s) is larger than the drive (%s). Nothing was written.");
        e("flash.overflow", "The image turned out to be larger than the drive.");
        e("flash.summary", "Image:    %s (%s)\nDrive:    %s   USB %s\nBackup:   first 16 MiB to %s\nVerify:   %s");
        e("flash.yes", "yes");
        e("flash.no", "no");
        e("flash.dry_done", "Dry run: all checks passed. Nothing was written.");
        e("flash.warning", "WARNING: everything on this drive will be permanently erased and cannot be undone.\n"
                + "The backup covers only the first 16 MiB, not the whole drive. Do not unplug the drive while it is working.\n"
                + "This is a USB drive, not your phone's internal storage.");
        e("flash.type_name", "To continue, type the drive name exactly (%s): ");
        e("flash.mismatch", "Does not match. Cancelled, nothing was written.");
        e("flash.type_erase", "Type ERASE (capital letters) to confirm: ");
        e("flash.extra_big", "Extra check: this drive is very large (%s). Make sure it is the right one, it may be a backup disk.");
        e("flash.extra_table", "Extra check: this drive already contains a partition table (it holds data).");
        e("flash.extra_tiny", "Extra check: the image is very small (%s). Is it the right file?");
        e("flash.cancelled_nothing", "Cancelled. Nothing was written.");
        e("flash.backup_start", "Saving a backup of the first %s of the drive...");
        e("flash.backup_saved", "Backup saved: %s");
        e("flash.backup_failed", "Backup failed: %s\nNothing was written.");
        e("flash.backup_short", "The backup file is incomplete.");
        e("flash.no_space", "Not enough free space for the backup.");
        e("flash.no_dir", "Cannot create the backup folder: %s");
        e("flash.verb_write", "Writing");
        e("flash.verb_verify", "Verifying");
        e("flash.verb_backup", "Backup");
        e("flash.verb_restore", "Restoring");
        e("flash.verb_image", "Reading image");
        e("flash.progress", "%s %s / %s (%d%%)  %s");
        e("flash.progress_unknown", "%s %s  %s");
        e("flash.write_done", "Done: %s written.");
        e("flash.verify_ok", "Verified: the drive matches the image (SHA-256 %s...).");
        e("flash.verify_fail", "VERIFY FAILED: the drive does not match the image. Try again or use another drive.\nBackup of the old start of the drive: %s");
        e("flash.verify_same", "The drive matches the image (%s compared).");
        e("flash.verify_differs", "The drive does NOT match the image.");
        e("flash.interrupted", "The write did not finish, so the drive holds a partly written image and is not usable.\nTo restore the old first 16 MiB: droidmux-flash restore %s");
        e("flash.write_error", "Write error: %s");
        e("flash.finished_hint", "You can unplug the drive now.");
        e("flash.sidecar_missing", "The info file %s next to the backup is missing, so it cannot be restored safely.");
        e("flash.sidecar_bad", "The info file %s is damaged or does not match the backup.");
        e("flash.size_mismatch", "This is not the same drive: the backup was made from %s, this drive is %s. Nothing was written.");
        e("flash.restore_summary", "Restore: %s (%s) onto %s");
        e("flash.restore_cancelled", "Restore cancelled. The drive may be partly restored; run restore again.");
        e("flash.restore_done", "Restored the first part of the drive from the backup.");
        e("flash.usage_windows", "Usage: droidmux-flash windows <windows.iso> [--device N] [--no-verify] [--dry-run]");
        e("flash.win_not_iso", "The file must be a Windows .iso.");
        e("flash.win_no_distro", "Windows mode needs a Linux distro for its tools. Install one first (droidmux-setup-components).");
        e("flash.win_path", "The ISO and the work folder must be on the phone storage (C:\\).");
        e("flash.win_block", "This drive uses %d-byte sectors. Windows mode supports only 512-byte drives (the normal kind).");
        e("flash.win_intro", "Windows mode (UEFI only): preparing the installer in %s. The first time it installs a few tools and needs internet.\nThe drive is not touched until the installer is ready and you confirm.");
        e("flash.win_check_failed", "Could not read the ISO or prepare the tools. Nothing was written.");
        e("flash.win_no_space", "Not enough free space: about %s needed, %s free. Nothing was written.");
        e("flash.win_plan", "Installer image about %s, temporary space needed about %s (removed afterwards).");
        e("flash.win_build_failed", "Building the installer failed or was cancelled. The drive was not touched.");
        e("flash.win_gpt_moved", "Moved the backup partition table to the end of the drive.");
        e("flash.win_gpt_failed", "Note: could not move the backup partition table (%s). The drive should still boot.");
        e("flash.win_boot_hint", "To install Windows: plug the drive into the PC, open its boot menu at startup (often F12, F10 or Esc) and choose the USB drive in UEFI mode. PCs that only support old BIOS boot cannot start it.");
        e("flash.error", "droidmux-flash: %s");

        e("side.distros", "Linux distros");
        e("pick.distro_missing", "%s (not installed)");
        e("pick.root", "Linux root shell...");
        e("pick.root_title", "Open a root shell in which distro?");
        e("setup.comp.distro", "%s (base system, about %s MB)");
        e("alp.no_space", "Not enough free space: about %s needed, %s available. Free some space and try again.");
        e("alp.home_backup", "Your home folders (%s) were saved to the Trash first. Use TRASH to restore them.");
        e("alp.backup_failed", "Could not save your files to the Trash (%s). Nothing was changed.");
        e("alp.keyring", "Setting up the pacman keyring (this can take several minutes)...");
        e("alp.keyring_failed", "The pacman keyring setup did not finish. Run later: pacman-key --init && pacman-key --populate");
        e("profile.bad_name", "Invalid account name '%s'. Use lowercase letters, digits, - and _ (max 31 characters).");
        e("profile.exists", "The account '%s' already exists.");
        e("profile.builtin", "The built-in account '%s' cannot be deleted.");
        e("profile.not_found", "No such account: %s");
        e("profile.bad_distro", "Unknown distro: %s (alpine, ubuntu, debian, arch, kali).");
        e("profile.distro_missing", "%s is not installed.");
        e("profile.head", "%s:");
        e("profile.row", "  %s %-14s uid %-6d %-24s %s");
        e("profile.full", "full rights");
        e("profile.limited_tag", "limited");
        e("profile.legend", "* = account used by new sessions.");
        e("profile.usage", "Usage: droidmux-profile [list | create <name> | delete <name> | default <name>] [--distro id]");
        e("profile.created", "Created account %s in %s (home %s).");
        e("profile.limited_note", "Limited accounts cannot install packages (proot has no sudo). Use droidmux or root for that.");
        e("profile.confirm_delete", "Delete account %s from %s? Its home folder goes to the Trash. [y/N]: ");
        e("profile.deleted", "Deleted account %s. Its files are in the Trash.");
        e("profile.default_set", "New sessions in %2$s now start as %1$s.");
        e("distro.row", "  %-8s %-14s [%s]  %s");
        e("distro.confirm_remove", "Remove %s? Home folders are saved to the Trash first, everything else is deleted. [y/N]: ");
        e("distro.removed", "%s was removed.");
        e("distro.remove_partial", "%s was only partly removed (some files could not be deleted).");
        e("distro.usage", "Usage: droidmux-distro [list | remove <id>]   ids: alpine ubuntu debian arch kali");
        e("side.alpine", "Linux (Alpine)");
        e("side.settings", "Settings");
        e("side.close_session", "Close session");

        e("pick.title", "Select the Shell you want to use.");
        e("pick.cmd", "Command Prompt");
        e("pick.ps", "PowerShell (basic)");
        e("pick.android", "Linux (Android sh)");
        e("pick.alpine", "Alpine Linux");
        e("pick.alpine_missing", "Alpine Linux (not installed)");
        e("pick.ubuntu", "Ubuntu");
        e("pick.ubuntu_missing", "Ubuntu (not installed)");
        e("side.ubuntu", "Linux (Ubuntu)");
        e("distro.not_installed", "%s is not installed yet. Run droidmux-setup-components in any session to download and install it (about %s).");
        e("distro.no_proot", "This build does not include proot for this CPU (%s), so Linux cannot run here.");
        e("set.main_distro", "Main Linux distro (runs plain commands such as python)");
        e("proot.starting", "Starting %s...");
        e("proot.start_failed", "Could not start %s (exit %d). See Settings > View diagnostic log. Close this session from the sidebar.");
        e("sh.tip", "Tip: %s");
        e("welcome.title", "Welcome to DroidMux");
        e("welcome.about", "About   : Windows-style terminal on top of a real Linux shell (Alpine, Ubuntu, Debian, Arch and Kali via proot)");
        e("welcome.version", "Version : %s");
        e("welcome.support", "Support : Android 7+");
        e("welcome.tips", "Tips    : %s");
        e("welcome.setup", "Setting up Alpine Linux (one time, about 4 MB)...");
        e("welcome.failed", "Alpine was not installed. Connect to the internet and run droidmux-setup-components.");
        e("welcome.ready", "Ready. Type droidmux to see the DroidMux commands.");
        e("tip.1", "Type droidmux to list all DroidMux commands.");
        e("tip.2", "C:\\ is phone storage (/sdcard in Linux). Each distro has its own home in /home/droidmux.");
        e("tip.3", "Install tools with winget, for example: winget install python");
        e("tip.4", "droidmux-setup-components installs Alpine, Ubuntu, Debian, Arch, Kali and common packages.");
        e("tip.5", "droidmux-setup-lang installs a custom language from a JSON file.");
        e("tip.6", "droidmux-setup-api connects Shizuku or another API provider for the API Shell.");
        e("tip.7", "Files removed with del or rmdir go to the Trash and can be restored.");
        e("tip.8", "In the API Shell, droidmux-undo reverts the last recorded change.");
        e("setup.comp.ubuntu", "Ubuntu (base system)");
        e("setup.state.main", "installed, main");
        e("setup.pkg_target", "Packages will be installed in: %s");
        e("setup.make_main", "Use %s as the main distro for plain commands? [y/N]: ");
        e("setup.main_set", "Main distro is now %s.");
        e("winget.using", "Using %s.");


        e("trash.title", "Trash");
        e("trash.empty_msg", "Empty. Files removed with del, rmdir or Remove-Item show up here.");
        e("trash.empty_button", "Empty Trash");
        e("trash.empty_confirm_title", "Empty Trash?");
        e("trash.empty_confirm", "Everything is deleted permanently and cannot be restored.");
        e("trash.restore", "Restore");
        e("trash.delete_forever", "Delete permanently");
        e("trash.restored", "Restored: %s");
        e("trash.restore_failed", "Restore failed: %s");
        e("trash.deleted", "Deleted permanently");
        e("trash.emptied", "%d item(s) deleted permanently");
        e("trash.moved", "Moved to Trash: %s  (restore with: restore %s)");
        e("trash.failed", "Failed: %s");
        e("trash.list_empty", "Trash is empty.");
        e("trash.hint", "Restore: restore <id>     Empty: trash /e");
        e("restore.usage", "Usage: restore <id>   (list ids with: trash)");
        e("restore.not_found", "Id not found: %s");
        e("restore.done", "Restored to: %s");
        e("restore.failed", "Restore failed: %s");

        e("set.title", "Settings");
        e("set.font", "Font size");
        e("set.default_shell", "Shell for New Session");
        e("set.ask", "Ask every time");
        e("set.edge", "Open sidebar by swiping from the left edge");
        e("set.allfiles_grant", "Grant all-files access");
        e("set.allfiles_ok", "All-files access: granted");
        e("set.log", "View diagnostic log");
        e("set.language", "Language");
        e("set.language_hint", "Install more with droidmux-setup-lang");

        e("log.title", "Diagnostic log");
        e("log.empty", "(log is empty)");
        e("log.copy", "Copy");
        e("log.clear", "Clear");
        e("log.copied", "Log copied");
        e("log.cleared", "Log cleared");

        e("sh.banner.cmd1", "DroidMux Terminal [Version %s]");
        e("sh.banner.cmd2", "Command Prompt style on top of the Android shell.");
        e("sh.banner.ps1", "DroidMux PowerShell (basic)");
        e("sh.banner.ps2", "Only some cmdlets. No variables, pipelines or .ps1 scripts yet.");
        e("sh.banner.drives", "C:\\ = phone storage. Type help for help.");
        e("sh.banner.noperm1", "WARNING: all-files access has not been granted, so C:\\ cannot be read.");
        e("sh.banner.noperm2", "Open the sidebar > Settings > Grant all-files access.");

        e("err.drive", "The system cannot find the drive specified.");
        e("err.path", "The system cannot find the path specified.");
        e("err.file_not_found", "File Not Found");
        e("err.exists", "A subdirectory or file %s already exists.");
        e("err.not_empty", "The directory is not empty: %s");
        e("err.invalid_dir", "The directory name is invalid: %s");
        e("err.denied", "Access is denied (protected): %s");
        e("err.no_match", "Cannot find: %s");
        e("err.exists_skip", "File already exists, not overwritten: %s");
        e("err.name_used", "Name already in use: %s");
        e("err.rename_failed", "Rename failed.");
        e("err.mkdir_failed", "Cannot create directory: %s");
        e("err.start_failed", "Cannot start command: %s");
        e("err.generic", "Error: %s");
        e("err.too_big", "File is larger than 1 MB, not shown. Use head, tail or less.");
        e("err.ps_path", "Cannot find path '%s' because it does not exist.");
        e("err.ps_notempty", "Directory '%s' is not empty. Add -Recurse to remove it.");
        e("err.ps_exists", "An item with the name '%s' already exists.");
        e("err.create_dir_failed", "Failed to create directory.");
        e("err.create_file_failed", "Failed to create file.");
        e("err.not_a_file", "The system cannot find the file specified: %s");

        e("dir.of", " Directory of %s");
        e("dir.files_label", "File(s)");
        e("dir.dirs_label", "Dir(s)");
        e("dir.bytes", "bytes");
        e("ps.directory", "    Directory: %s");

        e("copy.done", "%d file(s) copied.");
        e("move.done", "%d file(s) moved.");
        e("copy.usage", "Usage: copy <source> <destination>");
        e("move.usage", "Usage: move <source> <destination>");
        e("ren.usage", "Usage: ren <file> <new name>");
        e("date.now", "The current date is: %s");
        e("time.now", "The current time is: %s");
        e("where.usage", "Usage: where <command>");

        e("help.cmd", "Built-in commands (Command Prompt style):\n"
                + "  DIR [path] [/b] [/s]      CD [path]       CLS         ECHO text [> file]\n"
                + "  TYPE file                 MKDIR/MD dir    RMDIR/RD dir [/s]\n"
                + "  DEL file (* ? allowed)    COPY src dst    MOVE src dst   REN file new\n"
                + "  VER  DATE  TIME  WHOAMI  HOSTNAME  SET  WHERE  TASKLIST  EXIT\n"
                + "  TRASH [/e]                RESTORE id      C:  (drive)\n"
                + "\n"
                + "DEL and RMDIR move things to the Trash instead of deleting them.\n"
                + "Other commands (ls, python, nano, ping, ...) run in a Linux distro when one has the\n"
                + "command, otherwise in the Android shell.\n"
                + "C:\\ = phone storage (/storage/emulated/0). Linux homes live inside each distro (/home/droidmux).\n"
                + "DroidMux commands: type droidmux");
        e("help.ps", "Available cmdlets (basic):\n"
                + "  Get-ChildItem (ls, dir, gci) [-Path] [-Recurse] [-Name]\n"
                + "  Set-Location (cd, sl)   Get-Location (pwd)   Get-Content (cat, type)\n"
                + "  Copy-Item (cp)   Move-Item (mv)   Remove-Item (rm, del) [-Recurse]\n"
                + "  New-Item (ni) -ItemType Directory|File -Name x   mkdir   Rename-Item (ren)\n"
                + "  Clear-Host (cls)   Write-Host (echo)   Get-Process (ps)   Get-Date   exit\n"
                + "  trash   restore <id>\n"
                + "Not available yet: variables, pipelines, .ps1 scripts. Remove-Item moves to the Trash.\n"
                + "DroidMux commands: type droidmux");

        // ---- droidmux-boot
        e("boot.help", "droidmux-boot: autostart for scripts, tools and services (per distro)\n"
                + "  droidmux-boot list                          entries and their state\n"
                + "  droidmux-boot add <name> [--service]        create a script (/boot/<name>.sh) or a service (/boot/services/<name>/run)\n"
                + "  droidmux-boot enable|disable <name>         switch an entry on or off\n"
                + "  droidmux-boot appstart <name> on|off        run it when the app opens instead of when a session opens\n"
                + "  droidmux-boot run <name>                    run a script now / start a service now\n"
                + "  droidmux-boot stop <name> | stop-all        stop services\n"
                + "  droidmux-boot remove <name>                 move an entry to the Trash\n"
                + "  droidmux-boot log [name] [-n 40]            boot log, or the log of a service\n"
                + "  droidmux-boot safe                          stop everything and switch all entries off\n"
                + "  droidmux-boot on|off                        the main switch for all distros\n"
                + "  droidmux-boot export | import <file>        back up /boot to C:\\DroidMux\\boot-backup, or restore it\n"
                + "Add --distro <id> to use another distro. Boot never blocks a session: it runs in the background.\n"
                + "If something goes wrong: droidmux-boot off   (or create the file C:\\DroidMux\\no-boot)");
        e("boot.global_on", "Boot is on.");
        e("boot.global_off", "Boot is off. Nothing runs at boot until you run: droidmux-boot on");
        e("boot.stopped_all", "Stopped all running services.");
        e("boot.stopped_n", "Stopped %s service(s).");
        e("boot.header", "Boot entries in %s (boot is %s):");
        e("boot.marker", "[C:\\DroidMux\\no-boot exists: boot is skipped]");
        e("boot.row", "  %-8s %-24s %-4s %s");
        e("boot.empty", "No entries yet. Create one with: droidmux-boot add <name>   (add --service for a service)");
        e("boot.timeouts", "Script time limit: %s s. A service that keeps dying is restarted %s times, then switched off. Edit /boot/droidmux/config/boot.conf to change this.");
        e("boot.usage_add", "Usage: droidmux-boot add <name> [--service]   (name: letters, digits, . _ -)");
        e("boot.exists", "%s already exists.");
        e("boot.created_script", "Created %s. Edit it inside Linux (for example: nano %s). It runs once at boot.");
        e("boot.created_service", "Created service %s. Edit it inside Linux (for example: nano %s). Put the program in the foreground (use exec).");
        e("boot.usage_name", "Usage: droidmux-boot %s <name>");
        e("boot.unknown", "No boot entry named %s. See: droidmux-boot list");
        e("boot.enabled", "%s is on.");
        e("boot.disabled", "%s is off.");
        e("boot.usage_appstart", "Usage: droidmux-boot appstart <name> on|off");
        e("boot.appstart_set", "%s: app-start is %s.");
        e("boot.ask_remove", "Move %s to the Trash? You can restore it from there. [y/N]: ");
        e("boot.removed", "%s moved to the Trash.");
        e("boot.svc_started", "Service %s started.");
        e("boot.svc_already", "Service %s is already running.");
        e("boot.running", "Running %s ...");
        e("boot.exit", "Exit code: %s");
        e("boot.stopped", "Stopped %s.");
        e("boot.not_running", "%s is not running.");
        e("boot.no_log", "The log is empty.");
        e("boot.safe_info", "Safe mode for %s: all running services stop and every script and service is switched off (the files stay). The old settings are kept in boot.conf.bak.");
        e("boot.safe_ask", "Continue? [y/N]: ");
        e("boot.safe_done", "Done. Switch entries back on one by one with: droidmux-boot enable <name>");
        e("boot.export_failed", "Cannot back up /boot (is the distro working?).");
        e("boot.exported", "Backed up to %s");
        e("boot.usage_import", "Usage: droidmux-boot import <file.tar.gz>   (a file on C:\\ made by droidmux-boot export)");
        e("boot.import_missing", "Cannot use %s: it must be a file on C:\\.");
        e("boot.import_info", "Restore %s into /boot of %s. Files with the same name are overwritten.");
        e("boot.import_ask", "A backup of the current /boot is made first. Continue? [y/N]: ");
        e("boot.import_nosafety", "Cannot make the safety backup, so nothing was restored.");
        e("boot.import_failed", "Restore failed: %s");
        e("boot.imported", "Restored. The previous /boot was saved to %s");

        // ---- droidmux-plugin
        e("plugin.help", "droidmux-plugin: plugins that run inside Linux, with 3 access levels\n"
                + "  droidmux-plugin sample                      write a sample plugin to C:\\DroidMux\\plugins-inbox\\hello\n"
                + "  droidmux-plugin install <folder|file.tar.gz|https://...>   install (shows what it asks for, then asks you)\n"
                + "  droidmux-plugin install ... --instance      keep the store copy only for this instance (default: shared by all)\n"
                + "  droidmux-plugin inbox [name]                list / install plugins put in Android/data/com.droidmux.id/files/plugins (level 1-2)\n"
                + "  droidmux-plugin store [list|remove <name>]  private copies; deploy <name> puts one into this distro\n"
                + "  droidmux-plugin list | info <name>          installed plugins\n"
                + "  droidmux-plugin run <name> [command] [args] [--timeout S]\n"
                + "  droidmux-plugin level <name> [1|2|3]        show or change the access level\n"
                + "  droidmux-plugin enable|disable <name>\n"
                + "  droidmux-plugin autostart <name> on|off     run its boot script when the distro boots (Layanan or higher)\n"
                + "  droidmux-plugin forget <name>               forget \"always allow\" answers\n"
                + "  droidmux-plugin edit <name> [file]          edit its files (opens a Window)\n"
                + "  droidmux-plugin export <name>               save its files and data to C:\\DroidMux\\plugin-export\n"
                + "  droidmux-plugin data-import <name> <file>   restore its data\n"
                + "  droidmux-plugin remove <name> [--data]      to the Trash; with --data its data is deleted too\n"
                + "  droidmux-plugin audit [name]                what plugins did and what was refused\n"
                + "Levels: 1 Standar (own folders + C:\\DroidMux), 2 Layanan (+ notifications, keep-alive, Windows, autostart),\n"
                + "3 Aplikasi (+ open apps, clipboard, read settings; each asks you). Plugins never get Shizuku or ADB.\n"
                + "Add --distro <id> to use another distro.");
        e("inst.i_title", "Information Instance");
        e("inst.i_verify", "Verify   : %s");
        e("inst.i_help", "droidmux-intanceinfo [number|name] [--verify]\n  shows name, number, open sessions, location and the NIT (55-character identity number) of an instance.\n  Without a number it shows the instance you are in. --verify checks that the NIT in the folder and in the list agree.");
        e("tab.inst_title", "Instances");
        e("tab.sessions", "sessions");
        e("tab.inst_hint", "Tap a window to open it. Hold for more (rename, kill, delete). \u2715 stops it.");
        e("tab.new_session", "New session");
        e("tab.add_title", "Instances");
        e("tab.add_new", "New instance...");
        e("tab.add_deleted", "Deleted instances...");
        e("tab.name_title", "Name of the new instance (empty = automatic)");
        e("tab.rename_title", "Rename instance %s");
        e("tab.menu_info", "Info");
        e("tab.menu_rename", "Rename");
        e("tab.menu_clone", "Clone...");
        e("tab.menu_stop", "Stop");
        e("tab.menu_kill", "Kill");
        e("tab.menu_delete", "Delete...");
        e("tab.clone_hint", "To copy this instance, run in a terminal:\n  droidmux-instance clone %s");
        e("tab.stop_ask", "Stop all processes and sessions of instance %s (%s)? Its data stays.");
        e("tab.kill_ask", "Kill all processes of instance %s (%s) at once? Unsaved work in it is lost. Its data stays.");
        e("tab.close_ask", "Close the tab of instance %s (%s)? Its processes and sessions are stopped. Its data stays, and + opens it again.");
        e("tab.delete_title", "Delete instance %s (%s)");
        e("tab.delete_msg", "It is moved to a recoverable folder (+ > Deleted instances brings it back). Type its name to confirm: %s");
        e("tab.deleted_empty", "No deleted instances.");
        e("tab.restored", "Instance %s restored as number %s.");
        e("tab.info", "Folder: %s\nSize: %s\nDistros: %s\nState: %s\nNIT: %s");
        e("plugin.store_header", "Plugin store (private copies: shared by all instances, or only for this instance):");
        e("plugin.store_row", "  %s  %s  [%s]  level %s");
        e("plugin.store_none", "The store is empty. Installing a plugin puts a copy here.");
        e("plugin.store_usage", "Usage: droidmux-plugin store [list | remove <name> [--instance]]");
        e("plugin.store_missing", "No plugin called %s in the %s store.");
        e("plugin.store_remove_info", "The copy of %s in the %s store goes to the Trash. Plugins already installed in a distro stay.");
        e("plugin.store_removed", "%s removed from the store.");
        e("plugin.stored", "A verified copy of %s is kept in the %s store (put it in another distro with: droidmux-plugin deploy %s).");
        e("plugin.store_failed", "Could not keep a copy in the store: %s");
        e("plugin.deploy_usage", "Usage: droidmux-plugin deploy <name>   (installs it from the store into this distro)");
        e("plugin.deploy_missing", "No plugin called %s in the store. See: droidmux-plugin store");
        e("plugin.ext_unavailable", "External app storage is not available.");
        e("plugin.ext_level3", "%s asks for level 3 (Aplikasi). Plugins from the outside folder can only have level 1 or 2, because other apps can change that folder. Install it with: droidmux-plugin install <folder>");
        e("plugin.inbox_header", "Plugins waiting in %s");
        e("plugin.inbox_row", "  %s  (%s)");
        e("plugin.inbox_none", "Nothing there. Put a plugin folder or a .tar.gz file in that folder (level 1 and 2 only).");
        e("plugin.inbox_hint", "Install one with: droidmux-plugin inbox <name> [--instance]");
        e("plugin.no_manifest", "No plugin.json found.");
        e("plugin.bad_manifest", "plugin.json is not valid: %s");
        e("plugin.has_link", "The plugin contains a link or special file (%s). Plugins must be plain files.");
        e("plugin.too_big", "The plugin is too big (limit 2000 files, 64 MB).");
        e("plugin.rate", "too many requests, slow down");
        e("plugin.dangerous", "this kind of action is never allowed for plugins");
        e("plugin.unknown_action", "unknown action: %s");
        e("plugin.need_level", "needs level %s, this plugin has %s");
        e("plugin.refused", "refused by the user");
        e("plugin.what_open", "open the app %s");
        e("plugin.what_clip_get", "read the clipboard");
        e("plugin.what_clip_set", "put this text on the clipboard: %s");
        e("plugin.ask_title", "Plugin request");
        e("plugin.ask_msg", "The plugin \"%s\" (level %s) wants to:\n\n%s");
        e("plugin.allow_once", "Allow once");
        e("plugin.allow_always", "Always allow");
        e("plugin.deny", "Deny");
        e("plugin.killed_rate", "The plugin was stopped: it sent too many requests.");
        e("plugin.killed_time", "The plugin was stopped: time limit of %s s reached.");
        e("plugin.killed_hot", "The plugin was stopped: the phone is too hot or low on resources.");
        e("plugin.usage_name", "Usage: droidmux-plugin %s <name>");
        e("plugin.not_installed", "No plugin named %s is installed. See: droidmux-plugin list");
        e("plugin.header", "Plugins in %s:");
        e("plugin.none", "No plugins yet. Try: droidmux-plugin sample");
        e("plugin.row", "  %-16s %-8s level %-12s %s");
        e("plugin.state_changed", "files changed");
        e("plugin.state_broken", "broken");
        e("plugin.state_unapproved", "not approved");
        e("plugin.info", "Plugin %s\n  version: %s\n  about: %s\n  level: %s (the plugin asks for: %s)\n  enabled: %s, autostart: %s\n"
                + "  files: %s\n  size: %s files, %s KB\n  network (declared): %s, read-only (declared): %s");
        e("plugin.info_cmds", "  commands: %s   boot script: %s");
        e("plugin.info_remember", "  \"Always allow\" answers: %s");
        e("plugin.info_where", "  files: %s (inside Linux)   data: %s (private, shown only while it runs)");
        e("plugin.usage_install", "Usage: droidmux-plugin install <folder | file.tar.gz | https://...>");
        e("plugin.https_only", "Only https:// addresses are accepted.");
        e("plugin.downloading", "Downloading %s ...");
        e("plugin.src_missing", "Cannot use %s: give a folder or a .tar.gz file.");
        e("plugin.summary", "Plugin %s %s\n  about: %s\n  size: %s files, %s KB, fingerprint %s\n  network (declared): %s, read-only (declared): %s");
        e("plugin.net_note", "Note: proot cannot block the network or make a folder read-only, so those two lines are only what the plugin says about itself.");
        e("plugin.web_note", "This plugin comes from the internet, so it starts at level 1 Standar. %s");
        e("plugin.update_note", "This replaces the installed plugin (it now has level %s). The old files go to the Trash; its data is kept.");
        e("plugin.asks_level", "It asks for level %s:");
        e("plugin.level1", "Level 1, Standar: its own files and data, and C:\\DroidMux. It can only ask DroidMux to write a log line.");
        e("plugin.level2", "Level 2, Layanan: everything in Standar, plus notifications, keep-alive while it runs, its own Windows, and autostart at boot (if you allow it).");
        e("plugin.level3", "Level 3, Aplikasi: everything in Layanan, plus open another app, read or write the clipboard, read DroidMux settings. Each of those asks you first (or you choose Always allow). Shizuku/ADB, installing apps, flashing and security changes are NEVER available to plugins.");
        e("plugin.ask_install", "Install %s with level %s? [y/N]: ");
        e("plugin.ask_autostart", "Run its boot script (%s) every time the distro boots? [y/N]: ");
        e("plugin.copy_mismatch", "The copied files do not match the checked ones. Nothing was installed.");
        e("plugin.installed", "Installed %s with level %s. Files: %s (inside Linux).");
        e("plugin.try_run", "Run it with: droidmux-plugin run %s");
        e("plugin.usage_run", "Usage: droidmux-plugin run <name> [command] [args] [--timeout SECONDS]");
        e("plugin.is_disabled", "%s is switched off. Use: droidmux-plugin enable %s");
        e("plugin.changed", "The files of %s changed since you approved them, and it has level %s.");
        e("plugin.ask_reapprove", "Approve the changed files and run? [y/N]: ");
        e("plugin.declares_more", "Note: plugin.json now asks for level %s but you approved %s. Raise it with: droidmux-plugin level %s <n>");
        e("plugin.unknown_command", "%s has no such command. Commands: %s");
        e("plugin.pick_command", "Which command? %s has: %s   Use: droidmux-plugin run %s <command>");
        e("plugin.finished", "[%s finished with code %s after %s s]");
        e("plugin.enabled", "%s is on.");
        e("plugin.disabled", "%s is off.");
        e("plugin.level_now", "%s has level %s.");
        e("plugin.usage_level", "Usage: droidmux-plugin level <name> [1|2|3|standar|layanan|aplikasi]");
        e("plugin.level_same", "%s already has that level.");
        e("plugin.raise_info", "Raising %s to level %s gives it more:");
        e("plugin.raise_ask", "Raise %s to level %s? [y/N]: ");
        e("plugin.level_set", "%s now has level %s. Its \"Always allow\" answers were cleared.");
        e("plugin.usage_autostart", "Usage: droidmux-plugin autostart <name> on|off");
        e("plugin.no_boot", "%s has no boot script in plugin.json.");
        e("plugin.autostart_level", "Autostart needs level 2 Layanan or higher. Use: droidmux-plugin level %s 2");
        e("plugin.autostart_set", "%s: autostart is %s.");
        e("plugin.forgot", "%s: forgot %s \"Always allow\" answer(s).");
        e("plugin.remove_info", "Remove %s: its files go to the Trash (you can restore them). Its data stays; add --data to delete it too.");
        e("plugin.remove_info_data", "Remove %s: its files go to the Trash, and its DATA IS DELETED for good.");
        e("plugin.remove_ask", "Remove %s? [y/N]: ");
        e("plugin.remove_type", "Type the plugin name (%s) to confirm deleting its data: ");
        e("plugin.removed", "%s removed.");
        e("plugin.editing", "Opening %s (%s) in a Window. If you change files of a plugin with level 2 or 3, it asks you to approve them again on its next run.");
        e("plugin.export_failed", "Export failed: %s");
        e("plugin.exported", "Saved:\n  %s\n  %s");
        e("plugin.usage_dataimport", "Usage: droidmux-plugin data-import <name> <file.tar.gz>");
        e("plugin.dataimport_info", "This restores data into %s and overwrites files with the same name.");
        e("plugin.dataimport_ask", "A backup of the current data is made first. Continue? [y/N]: ");
        e("plugin.dataimported", "Data of %s restored. The previous data was saved to %s (if there was any).");
        e("plugin.audit_none", "Nothing in the audit log yet.");
        e("plugin.sample_exists", "The sample is already at %s");
        e("plugin.sample_made", "Sample plugin written to %s\nInstall it with: droidmux-plugin install %s");

        e("side.instances", "Instances");
        e("inst.help", "droidmux-instance: separate DroidMux instances (own distros, home, accounts, trash, boot, plugins)\n"
                + "  droidmux-instance list | status | info [n]      instances and what runs in them\n"
                + "  droidmux-instance create [name]                 new empty instance\n"
                + "  droidmux-instance use <n>                       new sessions open in instance n\n"
                + "  droidmux-instance rename <n> <name>\n"
                + "  droidmux-instance start <n>                     boot its distros now\n"
                + "  droidmux-instance stop <n> [--force]            stop its processes and close its sessions\n"
                + "  droidmux-instance restart <n>\n"
                + "  droidmux-instance kill <n> [--force]            kill its processes at once\n"
                + "  droidmux-instance clone <n> [name]              copy an instance (needs free space)\n"
                + "  droidmux-instance delete <n> | undelete | purge delete to a recoverable folder, restore, or erase for good\n"
                + "  droidmux-instance limit [max]                   how many instances may run at once\n"
                + "  droidmux-instance audit                         recent actions\n"
                + "All instances share one Android app: if Android kills DroidMux, every instance stops. C:\\DroidMux is shared.");
        e("inst.header", "Instances (running at most %s at once):");
        e("inst.row", "%s %s  %s  [%s]  distros: %s");
        e("inst.this", "this one");
        e("inst.star", "* = where new sessions open");
        e("inst.state_running", "running, %s process(es)");
        e("inst.state_stopped", "stopped");
        e("inst.crashed", "crashed (signal %s)");
        e("inst.exit", "exit %s");
        e("inst.min_ago", "%s min ago");
        e("inst.usage_n", "Usage: droidmux-instance %s <number|name>");
        e("inst.unknown", "No instance called %s.");
        e("inst.status_row", "%s  %s  %s process(es)  pids %s");
        e("inst.none_running", "No instance has running processes.");
        e("inst.calculating", "Calculating size...");
        e("inst.info", "Instance %s (%s)\n  folder:  %s\n  size:    %s\n  distros: %s\n  state:   %s\n  created: %s\n  active:  %s");
        e("inst.bad_name", "Names are 1-24 characters: letters, digits, space, _ . - and they start with a letter or digit.");
        e("inst.created", "Instance %s (%s) created, empty.\nUse it: droidmux-instance use %s, open a new session, then install a distro there.\nTo copy another instance instead: droidmux-instance clone <n> (new one is %s).");
        e("inst.use_ok", "New sessions now open in instance %s (%s).");
        e("inst.limit_warn", "Note: %s instances are already running, which is the limit. Raise it with droidmux-instance limit.");
        e("inst.limit_block", "Instance limit reached (%s running). Stop one or raise it with droidmux-instance limit.");
        e("inst.renamed", "Instance %s is now called %s.");
        e("inst.nothing_installed", "Instance %s has no distro yet. Run: droidmux-instance use %s, open a new session and install one.");
        e("inst.started", "Instance %s (%s): boot started for %s distro(s).");
        e("inst.stop_self", "You are inside instance %s. Add --force to stop it (this session will close).");
        e("inst.stopped", "Instance %s (%s) stopped (%s needed SIGKILL).");
        e("inst.stopped_hard", "Instance %s (%s) stopped; %s process(es) needed SIGKILL.");
        e("inst.kill_info", "This kills every process of instance %s (%s) at once. Unsaved work in it is lost.");
        e("inst.kill_ask", "Kill them? (y/N) ");
        e("inst.killed", "Instance %s (%s) killed.");
        e("inst.clone_running", "Instance %s is running. Stop it first.");
        e("inst.clone_nothing", "Instance %s has nothing to copy.");
        e("inst.clone_space", "Not enough free space: need about %s, free %s.");
        e("inst.clone_info", "Copy instance %s (%s): about %s needed, %s free. This can take several minutes.");
        e("inst.clone_ask", "Continue? (y/N) ");
        e("inst.cloning", "Copying...");
        e("inst.clone_failed", "Copy failed: %s");
        e("inst.cloned", "Instance %s copied to %s (%s). Use it: droidmux-instance use %s");
        e("inst.no_delete_0", "Instance 0 (Main) cannot be deleted.");
        e("inst.delete_self", "You are inside this instance. Switch with droidmux-instance use <n> first.");
        e("inst.delete_running", "Instance %s is running. Stop it first.");
        e("inst.delete_info", "Instance %s (%s), %s, is moved to a recoverable folder. Bring it back with droidmux-instance undelete.");
        e("inst.delete_type", "Type the name (%s) to confirm: ");
        e("inst.deleted", "Instance %s (%s) deleted.");
        e("inst.no_deleted", "No deleted instances.");
        e("inst.gone_row", "  %s  %s  deleted %s");
        e("inst.undelete_hint", "Restore one with: droidmux-instance undelete <number|name>");
        e("inst.undeleted", "Instance %s restored as number %s.");
        e("inst.purge_info", "%s deleted instance(s) will be erased for good. This cannot be undone.");
        e("inst.purge_type", "Type purge to confirm: ");
        e("inst.purged", "Erased.");
        e("inst.usage_limit", "Usage: droidmux-instance limit [1-8]");
        e("inst.limit", "At most %s instances run at once (hard maximum %s instances in total).");
        e("inst.audit_none", "Nothing in the audit log yet.");
        e("inst.too_many", "At most %s instances are allowed.");
        e("inst.name_taken", "The name %s is already used.");
        e("inst.cannot_move", "Cannot move %s");

        e("dm.list", "DroidMux commands:\n"
                + "  droidmux-setup-components   install Linux distros and packages\n"
                + "  droidmux-profile [list|create|delete|default] [name] [--distro id]   accounts per distro\n"
                + "  droidmux-distro [list|remove id]   list or remove installed distros\n"
                + "  start <program>             open a program in its own Window session\n"
                + "  run <program>               run it here (skips the automatic Window)\n"
                + "  droidmux-window auto [list|add|remove|on|off]   programs that open in a Window\n"
                + "  droidmux-setup-lang [file]  install a language file (JSON)\n"
                + "  droidmux-change-lang [code] switch language\n"
                + "  droidmux-setup-api [pkg]    choose the API provider (Shizuku or any provider app)\n"
                + "  droidmux-undo [list|N]      revert a change recorded by the API Shell\n"
                + "  droidmux-keepalive [on|off|status|allow]   keep servers alive in the background\n"
                + "  droidmux-thermal [status|on|off|resume]    heat / memory / battery guard\n"
                + "  droidmux-apk [setup|new|build|clean|list]   build simple Android apps on the phone\n"
                + "  droidmux-compiler [list|install|remove|build]   compilers and build tools inside Linux\n"
                + "  droidmux-plugin [sample|install|list|run|level|...]   plugins with 3 access levels (Standar, Layanan, Aplikasi)\n"
                + "  droidmux-intanceinfo [n] [--verify]   name, number, sessions, location and NIT of an instance\n"
                + "  droidmux-instance [list|create|use|start|stop|clone|delete|...]   separate instances (files/Apps/N)\n"
                + "  droidmux-boot [list|add|enable|run|log|safe|...]   autostart scripts and services from /boot\n"
                + "  droidmux-flash [list|write|windows|verify|restore]   write disk images / Windows installers to USB drives (OTG)\n"
                + "  winget install|uninstall|search|list|upgrade <name>   package manager (apk / apt / pacman)");

        e("lang.ask_path", "Path to the language JSON file (or type 'browse' to pick a file, Enter to cancel): ");
        e("lang.read_failed", "Cannot read the file: %s");
        e("lang.installed", "Installed language '%s' (%s).");
        e("lang.ask_activate", "Switch to it now? [Y/n]: ");
        e("lang.activated", "Language is now %s.");
        e("lang.template_written", "Template written to %s. Copy it, translate the values, then install it with droidmux-setup-lang.");
        e("lang.list_header", "Installed languages:");
        e("lang.ask_select", "Select a language (number or code, Enter to cancel): ");
        e("lang.not_found", "Unknown language: %s");
        e("lang.removed", "Removed language '%s'.");
        e("lang.cannot_remove", "Cannot remove: %s");
        e("lang.current", "(current)");
        e("lang.invalid", "Invalid language file: %s");
        e("lang.extra", "Note: %d key(s) were not recognised and are ignored; %d key(s) are missing and fall back to English.");

        e("setup.title", "DroidMux components");
        e("setup.row.perm", "[%s] File access (all files)");
        e("setup.row.proot", "[%s] proot (bundled, %s)");
        e("setup.ok", "OK");
        e("setup.missing", "MISSING");
        e("setup.state.installed", "installed");
        e("setup.state.not_installed", "not installed");
        e("setup.ask", "Select components to install (e.g. 1 3 4), 'all', or Enter to cancel: ");
        e("setup.nothing", "Nothing selected.");
        e("setup.needs_alpine", "Alpine Linux will be installed first (the selected packages need it).");
        e("setup.size_warn", "Up to about %s will be downloaded. Continue? [y/N]: ");
        e("setup.no_proot", "proot is not bundled for this CPU (%s). Linux cannot run on this phone with this build.");
        e("setup.done", "Done.");
        e("setup.failed", "Setup failed: %s");
        e("setup.perm_hint", "File access is missing: grant it in the sidebar > Settings.");

        e("alp.fetch_index", "Checking the latest %s release...");
        e("alp.download", "Downloading %s (%s)...");
        e("alp.verify", "Verifying checksum...");
        e("alp.extract", "Extracting (this can take a minute)...");
        e("alp.configure", "Configuring...");
        e("alp.test", "Testing proot...");
        e("alp.test_retry", "Retrying with seccomp disabled...");
        e("alp.ok", "%s %s is ready.");
        e("alp.fail_checksum", "Checksum mismatch: the download is corrupt.");
        e("alp.fail_test", "proot could not start Alpine. See the diagnostic log (Settings > View diagnostic log).");
        e("alp.no_network", "Cannot reach the Alpine server: %s");
        e("alp.not_installed_cmd", "No Linux distro is installed. Run droidmux-setup-components first.");
        e("setup.comp.alpine", "Alpine Linux (base system)");
        e("setup.comp.python", "python3 + pip");
        e("setup.item", "  %d) %s  [%s]");
        e("setup.installing_pkgs", "Installing packages: %s");
        e("setup.pkgs_failed", "apk exited with code %d. Check the output above and the network connection.");
        e("dm.unknown_option", "Unknown option: %s");
        e("winget.mapped", "%s -> %s");
        e("winget.python_hint", "python and pip are now available.");
        e("winget.bad_name", "Invalid package name: %s");
        e("pick.api", "API Shell (%s)");
        e("pick.api_missing", "API Shell (not set up)");
        e("sh.banner.api1", "DroidMux API Shell via %s");
        e("sh.banner.api2", "Commands run with the provider's privileges (shell/ADB level).");
        e("sh.banner.api3", "Dangerous commands ask for confirmation. droidmux-undo reverts recorded changes. Type help.");
        e("help.api", "API Shell: every line runs on the phone through the API provider.\n"
                + "  cd <dir>         change the working directory (provider side)\n"
                + "  clear, exit      clear the screen, close the session\n"
                + "  droidmux-undo    revert the last recorded change (list: droidmux-undo list)\n"
                + "  droidmux-setup-api   choose the API provider\n"
                + "Dangerous commands (pm disable/uninstall/clear, settings put, wm, rm, reboot ...) ask first.\n"
                + "rm on phone storage moves items to the DroidMux Trash (restore with: restore <id> in CMD).\n"
                + "Interactive programs (vi, top, ...) do not work here: there is no terminal on the provider side.");
        e("api.not_set_up", "No API provider is selected yet. Run droidmux-setup-api in any session, choose a provider (for example Shizuku), then open an API Shell.");
        e("api.scan_header", "API providers:");
        e("api.row", "  %d) %s  [%s]");
        e("api.state.ready", "ready");
        e("api.state.not_installed", "not installed");
        e("api.state.not_running", "installed, not running");
        e("api.state.needs_permission", "running, permission needed");
        e("api.state.no_service", "no API service");
        e("api.ask_select", "Select a provider (number, Enter to cancel): ");
        e("api.invalid", "Invalid choice: %s");
        e("api.not_found", "No API provider found for package: %s");
        e("api.trust", "%s will run the commands you type in the API Shell with its own privileges. DroidMux never shares this access with other apps. Use it? [y/N]: ");
        e("api.shizuku_hint", "Start Shizuku first (open the Shizuku app and start the service), then run droidmux-setup-api again.");
        e("api.permission_wait", "Waiting for the Shizuku permission dialog (approve it)...");
        e("api.permission_denied", "Permission was not granted.");
        e("api.set", "API provider set to %s.");
        e("api.open_ask", "Open an API Shell session now? [Y/n]: ");
        e("api.forgotten", "API provider removed.");
        e("api.status", "Current API provider: %s (%s)");
        e("api.current_none", "No API provider selected.");
        e("api.no_provider", "No API provider selected. Run droidmux-setup-api.");
        e("api.not_ready", "The API provider is not ready: %s. Run droidmux-setup-api.");
        e("api.exec_failed", "Provider error: %s");
        e("guard.title", "Dangerous command: %s");
        e("guard.compound", "This is a compound command: DroidMux cannot work out an undo for it.");
        e("guard.refused", "Refused: %s is a protected path.");
        e("guard.undo_yes", "Undo available: %s");
        e("guard.undo_no", "This cannot be undone.");
        e("guard.ask", "Run it? [y/N]: ");
        e("guard.ask_yes", "Type yes to run it: ");
        e("guard.skipped", "Not run.");
        e("guard.trash_note", "rm is redirected: items move to the DroidMux Trash instead of being deleted.");
        e("guard.display_hint", "If the screen becomes unusable, run: wm %s reset");
        e("guard.r.disable", "disables an app");
        e("guard.r.suspend", "suspends an app");
        e("guard.r.hide", "hides an app");
        e("guard.r.uninstall", "uninstalls an app");
        e("guard.r.clear", "deletes all data of an app");
        e("guard.r.permission", "changes an app permission");
        e("guard.r.setting", "changes a system setting");
        e("guard.r.display", "changes the screen size or density");
        e("guard.r.prop", "changes a system property");
        e("guard.r.service", "switches a system service");
        e("guard.r.power", "restarts or powers off the phone");
        e("guard.r.destroy", "can destroy data on a device");
        e("guard.r.recursive", "changes permissions recursively");
        e("guard.r.delete", "deletes files");
        e("undo.empty", "Nothing to undo.");
        e("undo.header", "Recorded changes (newest first):");
        e("undo.row", "  %d) %s  %s");
        e("undo.will", "Will undo: %s");
        e("undo.run", "Command: %s");
        e("undo.ask", "Undo this change? [y/N]: ");
        e("undo.done", "Undone: %s");
        e("undo.failed", "Undo failed (exit %d). The entry is kept.");
        e("undo.recorded", "Undo recorded: %s  (droidmux-undo)");
        e("undo.bad_number", "No recorded change with number %s.");
        e("alp.extract_hint", "This can take a few minutes on some phones. Keep DroidMux open.");
        e("alp.extracting", "Extracting... %d%%  (%d files)");
        e("thermal.pause", "[DroidMux] Paused %d processes for %d s (%s). They resume automatically.");
        e("thermal.resume", "[DroidMux] Resumed.");
        e("thermal.warn", "[DroidMux] The phone stays under load (%d pauses in a row). Consider stopping some work.");
        e("thermal.r.temp", "battery %s C");
        e("thermal.r.mem", "free memory %d%%");
        e("thermal.r.bat", "battery %d%%");
        e("thermal.r.lat", "system busy, scheduler delay %d ms");
        e("thermal.state.off", "off");
        e("thermal.state.idle", "idle");
        e("thermal.state.paused", "paused");
        e("thermal.state.cooldown", "cooldown");
        e("thermal.status", "Thermal guard : %s\nState         : %s\nBattery       : %s C, %s%% (%s)\nFree memory   : %s%%\nSched. delay  : %s ms\nLimits        : %s C, memory below %s%%, battery below %s%%\nPauses so far : %s (last: %s)");
        e("thermal.usage", "Usage: droidmux-thermal [status|on|off|resume]");
        e("thermal.on", "Thermal guard enabled.");
        e("thermal.off", "Thermal guard disabled.");
        e("thermal.resumed", "Resumed all processes paused by the guard.");
        e("thermal.needs_service", "The guard runs together with keep-alive. Run: droidmux-keepalive on");
        e("keepalive.on", "Keep-alive is on. DroidMux keeps the CPU and Wi-Fi awake in the background (see the notification).");
        e("keepalive.off", "Keep-alive is off.");
        e("keepalive.status", "Keep-alive: %s");
        e("keepalive.usage", "Usage: droidmux-keepalive [on|off|status|allow]");
        e("keepalive.allow", "Opening the battery optimization setting. Allow DroidMux to run in the background.");
        e("notif.title", "DroidMux is running");
        e("notif.line", "Guard: %s, battery %s C, free memory %s%%");
        e("notif.resume", "Resume now");
        e("notif.stop", "Stop");
        e("set.keepalive", "Keep running in background (keeps CPU and Wi-Fi awake)");
        e("set.thermal", "Resource guard: pause Linux processes for 15 s");
        e("set.temp", "Pause above battery temperature (C)");
        e("set.mem", "Pause when free memory is below (%)");
        e("set.bat", "Pause when battery is below (%), not charging");
        e("set.allow_bg", "Allow background running (battery optimization)");
        e("set.resume", "Resume paused processes now");
        e("winget.usage", "Usage: winget install|uninstall|search|list|upgrade <name>");
    }

    private I18n() {
    }

    static synchronized void init(Context c) {
        dir = new File(Inst.files(c), "lang");
        dir.mkdirs();
        extDir = PluginManager.externalSub(c, "lang");
        sp = c.getSharedPreferences("droidmux", Context.MODE_PRIVATE);
        load(sp.getString("lang", "en"));
    }

    private static void load(String wanted) {
        code = "en";
        cur = Collections.emptyMap();
        if ("en".equals(wanted)) return;
        File f = new File(dir, wanted + ".json");
        if (!f.isFile() && extDir != null) f = new File(extDir, wanted + ".json");
        if (!f.isFile()) return;
        try {
            Lang l = new Lang();
            Map<String, String> m = parse(readFile(f), l);
            cur = m;
            code = l.code;
        } catch (IOException ignored) {
            // fall back to English
        }
    }

    static String t(String key, Object... args) {
        String s = cur.get(key);
        if (s == null) s = EN.get(key);
        if (s == null) s = key;
        if (args.length == 0) return s;
        try {
            return String.format(Locale.US, s, args);
        } catch (RuntimeException e) {
            return s;
        }
    }

    static String currentCode() {
        return code;
    }

    static List<Lang> installed() {
        List<Lang> out = new ArrayList<>();
        Lang en = new Lang();
        en.code = "en";
        en.name = "English (default)";
        out.add(en);
        List<File> files = new ArrayList<>();
        File[] own = dir == null ? null : dir.listFiles();
        if (own != null) files.addAll(Arrays.asList(own));
        File[] outer = extDir == null ? null : extDir.listFiles();
        if (outer != null) files.addAll(Arrays.asList(outer));
        if (!files.isEmpty()) {
            List<Lang> extra = new ArrayList<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (File f : files) {
                if (!f.getName().endsWith(".json")) continue;
                try {
                    Lang l = new Lang();
                    parse(readFile(f), l);
                    if (seen.add(l.code)) extra.add(l);
                } catch (IOException ignored) {
                    // skip broken file
                }
            }
            Collections.sort(extra, new Comparator<Lang>() {
                @Override
                public int compare(Lang a, Lang b) {
                    return a.code.compareTo(b.code);
                }
            });
            out.addAll(extra);
        }
        return out;
    }

    static synchronized boolean set(String wanted) {
        for (Lang l : installed()) {
            if (l.code.equals(wanted)) {
                sp.edit().putString("lang", wanted).apply();
                load(wanted);
                return true;
            }
        }
        return false;
    }

    /** Validates and installs a language file; throws IOException with a readable reason. */
    static synchronized Lang install(String text, int[] unknownAndMissing) throws IOException {
        Lang l = new Lang();
        Map<String, String> m = parse(text, l);
        if (l.code.equals("en")) throw new IOException("the code 'en' is reserved for the built-in English");
        int unknown = 0;
        for (String k : m.keySet()) if (!EN.containsKey(k)) unknown++;
        int missing = 0;
        for (String k : EN.keySet()) if (!m.containsKey(k)) missing++;
        if (unknownAndMissing != null && unknownAndMissing.length >= 2) {
            unknownAndMissing[0] = unknown;
            unknownAndMissing[1] = missing;
        }
        if (unknown == m.size()) throw new IOException("none of the keys are known; start from the template (droidmux-setup-lang --template)");
        File f = new File(dir, l.code + ".json");
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return l;
    }

    static synchronized boolean remove(String wanted) throws IOException {
        if (wanted.equals("en")) throw new IOException("English is built in");
        File f = new File(dir, wanted + ".json");
        if (!f.isFile()) return false;
        if (wanted.equals(code)) set("en");
        return f.delete();
    }

    private static Map<String, String> parse(String text, Lang out) throws IOException {
        if (text.length() > 512 * 1024) throw new IOException("file is larger than 512 KB");
        try {
            JSONObject o = new JSONObject(text);
            String c = o.optString("code", "").trim();
            String n = o.optString("name", "").trim();
            if (!c.matches("[a-z]{2,3}(-[A-Za-z0-9]{2,8})?")) throw new IOException("'code' must look like id or pt-BR");
            if (n.isEmpty() || n.length() > 40) throw new IOException("'name' is missing or longer than 40 characters");
            JSONObject s = o.optJSONObject("strings");
            if (s == null) throw new IOException("'strings' object is missing");
            Map<String, String> m = new LinkedHashMap<>();
            Iterator<String> it = s.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = s.get(k);
                if (!(v instanceof String)) throw new IOException("value of '" + k + "' is not a string");
                m.put(k, (String) v);
            }
            out.code = c;
            out.name = n;
            return m;
        } catch (JSONException e) {
            throw new IOException("not valid JSON (" + e.getMessage() + ")");
        }
    }

    static String templateJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("code", "xx");
            o.put("name", "My language");
            JSONObject s = new JSONObject();
            for (Map.Entry<String, String> e : EN.entrySet()) s.put(e.getKey(), e.getValue());
            o.put("strings", s);
            return o.toString(2);
        } catch (JSONException e) {
            return "{}";
        }
    }

    private static String readFile(File f) throws IOException {
        if (f.length() > 512 * 1024) throw new IOException("file is larger than 512 KB");
        byte[] buf = new byte[(int) f.length()];
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            int n = 0, r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
        }
        return new String(buf, StandardCharsets.UTF_8);
    }

    static String readText(File f) throws IOException {
        return readFile(f);
    }

    static java.util.Set<String> knownKeys() {
        return EN.keySet();
    }
}
