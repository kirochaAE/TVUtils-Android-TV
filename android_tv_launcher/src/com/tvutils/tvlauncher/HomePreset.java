package com.tvutils.tvlauncher;

/** Built-in Home palettes and preferred grid density. IDs are persisted, not enum names. */
enum HomePreset {
    MIDNIGHT_SIGNAL("midnight_signal", "Midnight Signal", 4,
            0xff0a0b18, 0xff20213b, 0xfff5f6ff, 0xffb0b4cf, 0xff36e3c0),
    EMBER_CINEMA("ember_cinema", "Ember Cinema", 5,
            0xff1b0f0b, 0xff3a241d, 0xfffff2e5, 0xffdab9a8, 0xffffad66),
    ARCTIC_HORIZON("arctic_horizon", "Arctic Horizon", 6,
            0xff0b1d2c, 0xff1d3a50, 0xfff0faff, 0xffbcd8eb, 0xff8cddff),
    FOREST_LANTERN("forest_lantern", "Forest Lantern", 4,
            0xff0c1b14, 0xff20382a, 0xfff0f8e7, 0xffbfd5c1, 0xffd2eb82),
    ORCHID_DUSK("orchid_dusk", "Orchid Dusk", 5,
            0xff201229, 0xff3c2851, 0xfffff3ff, 0xffdcc5e9, 0xffffa7e0);

    final String id;
    final String title;
    final int columns;
    final int canvas;
    final int tile;
    final int ink;
    final int muted;
    final int accent;

    HomePreset(String id, String title, int columns, int canvas, int tile,
            int ink, int muted, int accent) {
        this.id = id;
        this.title = title;
        this.columns = columns;
        this.canvas = canvas;
        this.tile = tile;
        this.ink = ink;
        this.muted = muted;
        this.accent = accent;
    }

    static HomePreset fromId(String id) {
        for (HomePreset preset : values()) {
            if (preset.id.equals(id)) {
                return preset;
            }
        }
        return MIDNIGHT_SIGNAL;
    }
}
