package com.minimundo.next.host;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.minimundo.next.clone.VirtualApkImporter;
import com.minimundo.next.clone.VirtualPackageStore;

import java.util.ArrayList;
import java.util.List;

/** 添加/更换目标：从已安装应用里挑（支持搜索），结果集回传包名。 */
public class AddAppActivity extends Activity {

    private static final String TAG = "MiniMundoNext";
    public static final String EXTRA_PACKAGE = "com.minimundo.next.host.extra.package";
    private static final int REQ_PICK_APK = 1001;
    private volatile boolean importing;

    private LinearLayout appListContainer;
    private TextView emptyView;
    private EditText searchBox;
    private String query = "";

    private List<AppInfo> allApps = new ArrayList<>();
    private volatile boolean loading;
    private final android.os.Handler renderHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable renderTask = this::renderRows;
    private volatile String installingPkg;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUI());
        loadAppsAsync();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_APK && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            startInstallFromApk(data.getData());
        }
    }

    private void pickApkFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/vnd.android.package-archive");
        try {
            startActivityForResult(
                    Intent.createChooser(intent, "选择 APK 文件"), REQ_PICK_APK);
        } catch (Throwable t) {
            Log.w(TAG, "open apk picker failed", t);
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
        }
    }

    /** 私有导入并直接运行；绝不调用系统 PackageInstaller。 */
    private void startInstallFromApk(Uri apkUri) {
        if (importing) return;
        importing = true;
        Toast.makeText(this, "正在导入 APK，无需安装…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String pkg = null;
            String error = null;
            try {
                VirtualPackageStore.Record record = VirtualApkImporter.importUri(this, apkUri);
                pkg = record.packageName;
            } catch (Throwable t) {
                Log.w(TAG, "virtual APK import failed", t);
                error = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            }
            final String result = pkg;
            final String failure = error;
            runOnUiThread(() -> {
                importing = false;
                if (isFinishing() || isDestroyed()) return;
                if (result != null) finishWithPackage(result);
                else Toast.makeText(this, "APK 导入失败: " + failure,
                        Toast.LENGTH_LONG).show();
            });
        }, "mm-apk-import").start();
    }

    /** APK 安装完成回传：等包安装成功后再交回宿主列表。 */
    private void pollInstalledPackage(String rawPkg) {
        installingPkg = null;
        final String pkg = rawPkg;
        final boolean[] installed = {false};
        new Thread(() -> {
            for (int i = 0; i < 25 && !installed[0]; i++) {
                try {
                    Thread.sleep(200);
                    installed[0] = packageInstalled(pkg);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (installed[0]) {
                    finishWithPackage(pkg);
                } else {
                    Toast.makeText(this, "安装未完成，请手动选择 " + pkg,
                            Toast.LENGTH_LONG).show();
                    loadAppsAsync();
                }
            });
        }).start();
    }

    private boolean packageInstalled(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private String archivePackage(String apkPath) {
        if (apkPath == null) {
            return null;
        }
        try {
            PackageInfo pi = getPackageManager().getPackageArchiveInfo(apkPath, 0);
            return pi != null ? pi.packageName : null;
        } catch (Throwable t) {
            Log.w(TAG, "archive package parse failed", t);
            return null;
        }
    }

    private String copyApkToCache(Uri apkUri) {
        try (java.io.InputStream in = getContentResolver().openInputStream(apkUri)) {
            if (in == null) {
                return null;
            }
            java.io.File apkFile = new java.io.File(getCacheDir(), "picked.apk");
            try (java.io.OutputStream out = new java.io.FileOutputStream(apkFile)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            return apkFile.getAbsolutePath();
        } catch (Throwable t) {
            Log.w(TAG, "copy apk to cache failed", t);
            return null;
        }
    }

    private void finishWithPackage(String pkg) {
        Toast.makeText(this, "已选择 " + pkg, Toast.LENGTH_SHORT).show();
        Intent data = new Intent().putExtra(EXTRA_PACKAGE, pkg);
        setResult(RESULT_OK, data);
        finish();
    }

    private View buildUI() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setPadding(Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 20), Ui.dp(this, 6));
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView backBtn = Ui.pill(this, "‹", 0x00000000, Ui.TEXT, 0f);
        backBtn.setTextSize(22);
        backBtn.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), 0);
        backBtn.setOnClickListener(v -> finish());
        header.addView(backBtn);

        TextView title = new TextView(this);
        title.setText("添加应用");
        title.setTextSize(18);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Ui.TEXT);
        header.addView(title);
        root.addView(header);

        TextView fileBtn = Ui.pill(this, "从 APK 文件添加", 0x00000000, Ui.PRIMARY, 22f);
        fileBtn.setBackground(Ui.outline(0x00000000, Ui.PRIMARY, Ui.dp(this, 1), 22f));
        fileBtn.setTextSize(14);
        fileBtn.setTypeface(Typeface.DEFAULT_BOLD);
        fileBtn.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        LinearLayout.LayoutParams fileParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fileParams.setMargins(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), 0);
        fileBtn.setLayoutParams(fileParams);
        fileBtn.setOnClickListener(v -> pickApkFile());
        root.addView(fileBtn);

        searchBox = new EditText(this);
        searchBox.setHint("搜索应用");
        searchBox.setTextSize(14);
        searchBox.setTextColor(Ui.TEXT);
        searchBox.setHintTextColor(Ui.TEXT_2);
        searchBox.setSingleLine(true);
        searchBox.setBackground(Ui.round(Ui.CARD, 20f));
        searchBox.setPadding(Ui.dp(this, 16), Ui.dp(this, 9), Ui.dp(this, 16), Ui.dp(this, 9));
        LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchParams.setMargins(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 4));
        searchBox.setLayoutParams(searchParams);
        searchBox.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                query = s.toString();
                scheduleRender();
            }
        });
        root.addView(searchBox);

        TextView sectionTitle = new TextView(this);
        sectionTitle.setText("从已安装的应用中选择目标");
        sectionTitle.setTextSize(13);
        sectionTitle.setTextColor(Ui.TEXT_2);
        sectionTitle.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 4));
        root.addView(sectionTitle);

        ScrollView scrollView = new ScrollView(this);
        appListContainer = new LinearLayout(this);
        appListContainer.setOrientation(LinearLayout.VERTICAL);
        appListContainer.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), Ui.dp(this, 16));
        scrollView.addView(appListContainer);
        scrollView.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(scrollView);

        emptyView = new TextView(this);
        emptyView.setTextSize(13);
        emptyView.setTextColor(Ui.TEXT_2);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(0, Ui.dp(this, 32), 0, Ui.dp(this, 32));

        return root;
    }

    /**
     * 应用目录交给 {@link AppCatalog}：一次扫描进程内缓存，主界面与本页共用。
     * 本页只按 HostApps 过滤并渲染，图标按行懒加载。
     */
    private void loadAppsAsync() {
        if (loading) {
            return;
        }
        loading = true;
        if (allApps.isEmpty()) {
            showState("加载中…");
        }
        AppCatalog.load(this, entries -> {
            loading = false;
            if (isFinishing() || isDestroyed()) {
                return;
            }
            java.util.Set<String> addedPackages =
                    new java.util.HashSet<>(HostApps.added(this));
            List<AppInfo> list = new ArrayList<>(entries.size());
            for (AppCatalog.Entry e : entries) {
                if (addedPackages.contains(e.pkg)) {
                    continue;
                }
                AppInfo info = new AppInfo();
                info.packageName = e.pkg;
                info.appName = e.label != null ? e.label : e.pkg;
                info.entry = e;
                list.add(info);
            }
            allApps = list;
            renderRows();
        });
    }

    /** 搜索框每敲一个字就重建全部行，改成 120ms 防抖合并。 */
    private void scheduleRender() {
        renderHandler.removeCallbacks(renderTask);
        renderHandler.postDelayed(renderTask, 120L);
    }

    @Override
    protected void onDestroy() {
        renderHandler.removeCallbacks(renderTask);
        super.onDestroy();
    }

    private void renderRows() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        appListContainer.removeAllViews();
        String q = query.trim().toLowerCase(java.util.Locale.ROOT);
        List<AppInfo> visible = new ArrayList<>();
        for (AppInfo info : allApps) {
            if (q.isEmpty() || info.appName.toLowerCase(java.util.Locale.ROOT).contains(q)
                    || info.packageName.toLowerCase(java.util.Locale.ROOT).contains(q)) {
                visible.add(info);
            }
        }
        if (visible.isEmpty()) {
            emptyView.setText(loading ? "加载中…"
                    : (allApps.isEmpty() ? "没有可添加的应用" : "没有匹配的应用"));
            appListContainer.addView(emptyView);
            return;
        }
        for (AppInfo info : visible) {
            appListContainer.addView(buildAppItem(info));
        }
    }

    private void showState(String text) {
        appListContainer.removeAllViews();
        emptyView.setText(text);
        appListContainer.addView(emptyView);
    }

    private View buildAppItem(final AppInfo info) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setBackground(Ui.round(Ui.CARD, 14f));
        item.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        item.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams itemParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        itemParams.bottomMargin = Ui.dp(this, 6);
        item.setLayoutParams(itemParams);

        ImageView icon = new ImageView(this);
        if (info.entry != null && info.entry.icon != null) {
            icon.setImageDrawable(info.entry.icon);
        } else if (info.entry != null) {
            AppCatalog.loadIcon(this, info.entry, icon::setImageDrawable);
        }
        LinearLayout.LayoutParams iconParams =
                new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36));
        iconParams.rightMargin = Ui.dp(this, 12);
        icon.setLayoutParams(iconParams);
        item.addView(icon);

        TextView appName = new TextView(this);
        appName.setText(info.appName);
        appName.setTextSize(14);
        appName.setTextColor(Ui.TEXT);
        appName.setSingleLine(true);
        appName.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        item.addView(appName);

        final TextView addBtn = Ui.pill(this, "添加", Ui.PRIMARY, 0xFFFFFFFF, 16f);
        addBtn.setPadding(Ui.dp(this, 14), Ui.dp(this, 5), Ui.dp(this, 14), Ui.dp(this, 5));
        addBtn.setOnClickListener(v -> {
            Toast.makeText(this, "已选择 " + info.appName, Toast.LENGTH_SHORT).show();
            Intent data = new Intent().putExtra(EXTRA_PACKAGE, info.packageName);
            setResult(RESULT_OK, data);
            finish();
        });
        item.addView(addBtn);

        return item;
    }

    private static class AppInfo {
        String packageName;
        String appName;
        AppCatalog.Entry entry;
    }
}
