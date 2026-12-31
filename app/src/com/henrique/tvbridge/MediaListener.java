package com.henrique.tvbridge;

import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

public class MediaListener extends NotificationListenerService {
    public static MediaListener instance;
    @Override public void onListenerConnected() { instance = this; }
    @Override public void onListenerDisconnected() { if (instance == this) instance = null; }
    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        // Só precisamos da permissão para enxergar as sessões de mídia ativas.
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
    }
}
