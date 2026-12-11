package dev.v70cast.proto;

/** The dash sizes we can drive. Each expects a different picture format. */
public enum Screen {
    INCH_4_3("4.3 inch (V70 and similar)", 480, 272, 10, "192.168.169.1"),
    INCH_5("5 inch (M5 and similar)", 848, 480, 30, "192.168.1.1"),
    INCH_7("7 inch (E300P and similar)", 1024, 600, 25, "192.168.1.1");

    public static final int H264_BITRATE = 2_000_000;
    public final String title, ip;
    public final int width, height, fps;

    Screen(String title, int width, int height, int fps, String ip) {
        this.title = title; this.width = width; this.height = height; this.fps = fps; this.ip = ip;
    }
    public boolean jpeg() { return this == INCH_4_3; }
    /** The 7-inch dash wants its video inside a KCP connection. */
    public boolean kcp() { return this == INCH_7; }

    public static Screen named(String name) {
        for (Screen s : values()) if (s.name().equals(name)) return s;
        return INCH_4_3;
    }
}
