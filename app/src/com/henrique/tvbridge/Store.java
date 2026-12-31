package com.henrique.tvbridge;

public final class Store {
    public static volatile String lastReport = "(no reading yet)";
    public static volatile String lastAction = "(no action yet)";

    private Store() {}
}
