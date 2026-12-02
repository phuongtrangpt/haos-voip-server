package vn.vietphuong.voip;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class DismissCall extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        CallAlerts.cancel(context, intent.getStringExtra("call"));
    }
}
