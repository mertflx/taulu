package app.taulu.tv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Mi Box açıldığında Taulu'u başlatır (Android 9 arka plandan activity başlatmaya izin verir). */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        TauluService.start(context);
        Intent start = new Intent(context, MainActivity.class);
        start.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(start);
    }
}
