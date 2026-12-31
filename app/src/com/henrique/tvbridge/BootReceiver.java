package com.henrique.tvbridge;
import android.content.*;
import android.provider.Settings;
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) { SelfEnable.tryEnable(c); }
}
