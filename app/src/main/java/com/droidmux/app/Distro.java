package com.droidmux.app;

/** The Linux distributions DroidMux can run under proot. */
enum Distro {
    ALPINE("alpine", "Alpine Linux", "/bin/sh", Pm.APK, 4),
    UBUNTU("ubuntu", "Ubuntu", "/bin/bash", Pm.APT, 30),
    DEBIAN("debian", "Debian", "/bin/bash", Pm.APT, 50),
    ARCH("arch", "Arch Linux", "/bin/bash", Pm.PACMAN, 150),
    KALI("kali", "Kali Linux", "/bin/bash", Pm.APT, 120);

    enum Pm {APK, APT, PACMAN}

    final String id;
    final String label;
    /** Interactive login shell inside the distro. */
    final String shell;
    final Pm pm;
    /** Rough download size in MB (the real size is shown before downloading when the server tells it). */
    final int approxMb;

    Distro(String id, String label, String shell, Pm pm, int approxMb) {
        this.id = id;
        this.label = label;
        this.shell = shell;
        this.pm = pm;
        this.approxMb = approxMb;
    }

    /** The distro with this id, or null. */
    static Distro byId(String id) {
        if (id == null) return null;
        for (Distro d : values()) if (d.id.equalsIgnoreCase(id)) return d;
        return null;
    }

    static Distro of(String id) {
        Distro d = byId(id);
        return d == null ? ALPINE : d;
    }
}
