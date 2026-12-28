CloudStream for Linux (EXPERIMENTAL)
====================================

This is an experimental build of CloudStream for Linux (x86-64).
The Windows version is the main one; expect rough edges here and please report them
(Settings > About > Copy diagnostics, then a GitHub issue or the Discord server).

Packages available
------------------
  - Debian / Ubuntu / Mint / Pop!_OS (.deb):
      sudo apt install ./CloudStream-*-linux-x64.deb

  - Fedora / RHEL / Nobara / openSUSE (.rpm):
      Fedora/RHEL:  sudo dnf install ./CloudStream-*-linux-x64.rpm
      openSUSE:     sudo zypper install --allow-unsigned-rpm ./CloudStream-*-linux-x64.rpm

  - Arch Linux / Manjaro / CachyOS / EndeavourOS (.pkg.tar.xz):
      sudo pacman -U ./CloudStream-*-linux-x64.pkg.tar.xz

  - Universal AppImage (.AppImage — works on most distros, SteamOS, Bazzite):
      chmod +x CloudStream-*-linux-x64.AppImage
      ./CloudStream-*-linux-x64.AppImage
      (Make sure libmpv is installed on your system; see below.)

  - Portable archive (.tar.gz):
      1. Unpack:            tar xzf CloudStream-*-linux-x64.tar.gz
      2. Install libmpv:    Debian/Ubuntu: sudo apt install libmpv2      (older releases: libmpv1)
                            Fedora:        sudo dnf install mpv-libs
                            openSUSE:      sudo zypper install libmpv2
                            Arch:          sudo pacman -S mpv
      3. Run:               ./CloudStream/bin/CloudStream
      Optional: ./CloudStream/install-desktop-entry.sh adds CloudStream to your app menu.

Data folder
-----------
Your data (settings, extensions, library) is kept in ~/.local/share/CloudStream
unless a "data" folder or portable.txt sits next to the unpacked tarball app.

What is different from Windows
------------------------------
  - No extension sandbox: extensions run inside the app (the Windows sandbox is made of
    Windows parts). Install only extensions from repositories you trust.
  - No built-in browser page: sites behind a Cloudflare check may not open, and
    "Pass Cloudflare" / WebView features are not available.
  - No tray notifications, media keys, Windows Hello or in-app updates.
  - Video is played by your system's libmpv; hardware decoding depends on its drivers.
