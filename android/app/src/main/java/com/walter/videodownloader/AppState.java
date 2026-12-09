package com.walter.videodownloader;

public class AppState {
    public static volatile boolean running = false;
    public static volatile boolean mp3Only = false;
    public static volatile String status = "";
    public static volatile int percent = -1;
    public static volatile String currentName = "";
}
