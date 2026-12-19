package com.minimundo.next.clone;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** 清单占坑 Service，生命周期转发给 {@link ServiceDispatcher}。 */
public class CloneStubService extends Service {

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return ServiceDispatcher.onStart(this, intent, flags, startId);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return ServiceDispatcher.onBind(this, intent);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        return ServiceDispatcher.onUnbind(this, intent);
    }

    @Override
    public void onDestroy() {
        ServiceDispatcher.onDestroy(this);
        super.onDestroy();
    }

    public static class Stub1 extends CloneStubService {
    }

    public static class Stub2 extends CloneStubService {
    }

    public static class Stub3 extends CloneStubService {
    }
}
