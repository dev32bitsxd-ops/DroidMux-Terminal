package com.droidmux.app;

/** The Linux distributions DroidMux can run under proot. */
enum Distro {
    ALPINE("alpine", "Alpine Linux", "/bin/sh"),
    UBUNTU("ubuntu", "Ubuntu", "/bin/bash");

    final String id;
    final String label;
    /** Interactive login shell inside the distro. */
    final String shell;

    Distro(String id, String label, String shell) {
        this.id = id;
        this.label = label;
        this.shell = shell;
    }

    static Distro of(String id) {
        for (Distro d : values()) if (d.id.equals(id)) return d;
        return ALPINE;
    }

    Distro other() {
        return this == ALPINE ? UBUNTU : ALPINE;
    }
}
