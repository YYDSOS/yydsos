package com.minimundo.next.stub;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;

import com.minimundo.next.core.Engine;

/**
 * 引擎自举 provider（MundoSupervisorProvider 复刻）。
 *
 * <p>ContentProvider 安装（installContentProviders）早于
 * Application.onCreate、早于一切业务代码——这是进程内可及的最早
 * 业务挂点。Mundo 用它初始化 supervisor 单例（其 dex 有
 * "Supervisor must not be null" 保护，摘除 provider 引擎即瘫，
 * 是壳兼容测试 v1 卡死的根因）。本类同责：进程一落地就完成
 * hook 安装，后续 getService/Singleton 全部命中代理。</p>
 */
public class BootstrapProvider extends ContentProvider {

    @Override
    public boolean onCreate() {
        // 即使 attachBaseContext 中的提前启动失败，也在最早的 Provider 入口再试一次。
        com.minimundo.next.EngineApp.startLogCapture(getContext());
        Engine.attach(getContext());
        Engine.selfBootstrap();
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
