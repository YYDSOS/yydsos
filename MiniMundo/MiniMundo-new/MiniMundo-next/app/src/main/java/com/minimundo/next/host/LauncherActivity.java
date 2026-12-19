package com.minimundo.next.host;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Process;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.minimundo.next.clone.CloneConfig;
import com.minimundo.next.clone.CloneRuntime;
import com.minimundo.next.clone.IntentRedirector;
import com.minimundo.next.clone.Sandbox;
import com.minimundo.next.clone.LoadState;
import com.minimundo.next.clone.TargetResetReceiver;
import com.minimundo.next.clone.VirtualComponentResolver;
import com.minimundo.next.clone.VirtualPackageStore;
import com.minimundo.next.core.CompatFlags;
import com.minimundo.next.core.Engine;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 宿主主页（PulseLite 风格）：标题栏 + 搜索 + 目标卡片 + 添加应用入口。
 *
 * <p>选择目标、权限、诊断等行为逻辑全部保留：目标写入 {@link CloneConfig}，
 * 启动交给 {@code :target} 进程；「添加应用」进 {@link AddAppActivity}
 * 挑选后通过结果集回传包名。</p>
 */
public class LauncherActivity extends Activity {

    private static final String TAG = "MiniMundoNext";
    private static final int REQ_PERMISSIONS = 20001;
    private static final int REQ_ALL_FILES = 20002;
    private static final int REQ_ADD_APP = 20003;
    private static final int REQ_EXPORT_LOGS = 20004;

    private LinearLayout root;
    private LinearLayout appsList;
    private TextView addBtn;
    private TextView status;
    private TextView emptyView;

    private List<AppRow> rows = new ArrayList<>();
    private volatile boolean loading;
    private final android.os.Handler mainHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private String pendingQuery = "";
    /** 切换代号：连点/改选时旧的等待线程作废，避免重复 startActivity。 */
    private int switchGeneration;
    private final Runnable searchTask = () -> renderSearchList(pendingQuery);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CloneConfig.load(this);
        String target = CloneConfig.target();
        // 只有「分身」快捷图标自动进入目标；管理图标必须始终进管理界面。
        // 走 selectTarget 而不是直接 launchTarget：:target 里可能还跑着上一个
        // 目标，直接投 launch 会落进装载着旧目标的进程（失败页且不自愈）。
        boolean cloneEntry = viaCloneEntry() && CloneConfig.autoLaunch() && target != null;
        if (cloneEntry && !targetProcessStale(target) && launchTarget(target)) {
            return;
        }
        setContentView(buildUI());
        loadAppsAsync();
        renderAppsList();
        updateStatus();
        if (cloneEntry) {
            Log.i(TAG, "clone entry: switching to " + target);
            selectTarget(target);
        }
    }

    /** 本次启动是否来自「分身」快捷图标（独立 Activity 子类）。 */
    private boolean viaCloneEntry() {
        // getClass() 是实际实例化的类，比 getComponentName()/getIntent().getComponent()
        // 可靠：后两者取决于系统有没有把隐式启动 intent 解析成显式组件。
        return getClass() == CloneEntryActivity.class;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (root != null) {
            loadAppsAsync();
            updateStatus();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_EXPORT_LOGS) {
            if (isFinishing() || isDestroyed()) return;
            if (resultCode == RESULT_CANCELED) {
                showLogMessage("已取消日志导出");
            } else if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                showLogMessage("日志导出失败：未取得保存位置");
            } else {
                exportLogsAsync(data.getData());
            }
        } else if (requestCode == REQ_ALL_FILES) {
            updateStatus();
        } else if (requestCode == REQ_ADD_APP && resultCode == RESULT_OK
                && data != null) {
            String pkg = data.getStringExtra(AddAppActivity.EXTRA_PACKAGE);
            if (pkg != null) {
                addApp(pkg);
            }
        }
    }

    /** 加入已添加列表并设为当前目标，不自动启动。 */
    private void addApp(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        HostApps.add(this, pkg);
        CloneConfig.setTarget(this, pkg);
        renderAppsList();
        updateStatus();
        Toast.makeText(this, "已添加 " + pkg + "，点击“启动”打开", Toast.LENGTH_SHORT).show();
    }

    /** 已添加列表主渲染：按 HostApps 顺序展示当前收藏。 */
    private void renderAppsList() {
        if (appsList == null || emptyView == null) {
            return;
        }
        appsList.removeAllViews();
        List<String> added = HostApps.added(this);
        if (added.isEmpty()) {
            emptyView.setText("还没有添加应用，点击下方“＋ 添加应用”");
            emptyView.setVisibility(View.VISIBLE);
            return;
        }
        emptyView.setVisibility(View.GONE);
        String target = CloneConfig.target();
        for (String pkg : added) {
            AppRow row = findRow(pkg);
            if (row != null) {
                appsList.addView(buildRow(row, pkg.equals(target)));
            } else {
                appsList.addView(buildMissingRow(pkg));
            }
        }
    }

    /** 列表缺失应用行（未安装或扫描未命中）：只显示包名与「启动」。 */
    private View buildMissingRow(final String pkg) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setBackground(Ui.round(Ui.CARD, 16f));
        item.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
        item.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams itemParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        itemParams.bottomMargin = Ui.dp(this, 8);
        item.setLayoutParams(itemParams);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView name = new TextView(this);
        name.setText(pkg);
        name.setTextSize(15);
        name.setTextColor(Ui.TEXT);
        info.addView(name);

        TextView sub = new TextView(this);
        sub.setText("未找到已安装入口");
        sub.setTextSize(11);
        sub.setTextColor(Ui.TEXT_2);
        info.addView(sub);
        item.addView(info);

        TextView open = Ui.pill(this, "启动", Ui.PRIMARY, 0xFFFFFFFF, 18f);
        open.setPadding(Ui.dp(this, 16), Ui.dp(this, 6), Ui.dp(this, 16), Ui.dp(this, 6));
        open.setOnClickListener(v -> launchApp(pkg));
        item.addView(open);

        item.setOnLongClickListener(v -> {
            showAppOptions(pkg);
            return true;
        });

        return item;
    }

    /** 长按包名行：虚拟定位 / 移除 / 取消目标。 */
    private void showAppOptions(final String pkg) {
        CharSequence[] items = CloneConfig.target() != null
                ? new CharSequence[] {"虚拟定位", "从已添加中移除", "取消目标"}
                : new CharSequence[] {"虚拟定位", "从已添加中移除"};
        new AlertDialog.Builder(this)
                .setTitle(pkg)
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        Intent loc = new Intent(this, LocationActivity.class);
                        loc.putExtra(LocationActivity.EXTRA_PKG, pkg);
                        loc.putExtra(LocationActivity.EXTRA_LABEL, labelOf(pkg));
                        startActivity(loc);
                    } else if (which == 1) {
                        removeApp(pkg);
                    } else {
                        cancelTarget();
                    }
                })
                .show();
    }

    /** 应用显示名；取不到就用包名。 */
    private String labelOf(String pkg) {
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            return label == null ? pkg : label.toString();
        } catch (Throwable t) {
            return pkg;
        }
    }

    private View buildUI() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Ui.BG);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setPadding(Ui.dp(this, 20), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 6));
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("MiniMundo 多开");
        title.setTextSize(19);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Ui.TEXT);
        title.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(title);

        TextView locBtn = Ui.pill(this, "定位", Ui.CHIP, Ui.PRIMARY, 16f);
        locBtn.setPadding(Ui.dp(this, 14), Ui.dp(this, 6), Ui.dp(this, 14), Ui.dp(this, 6));
        LinearLayout.LayoutParams locParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        locParams.rightMargin = Ui.dp(this, 8);
        locBtn.setLayoutParams(locParams);
        locBtn.setOnClickListener(v -> startActivity(new Intent(this, LocationActivity.class)));
        header.addView(locBtn);

        TextView settingsBtn = Ui.pill(this, "设置", Ui.CHIP, Ui.PRIMARY, 16f);
        settingsBtn.setPadding(Ui.dp(this, 14), Ui.dp(this, 6), Ui.dp(this, 14), Ui.dp(this, 6));
        settingsBtn.setOnClickListener(v -> showSettings());
        header.addView(settingsBtn);
        box.addView(header);

        LinearLayout searchBox = buildSearchBox();
        box.addView(searchBox);

        mainScroll = new ScrollView(this);
        mainScroll.setFillViewport(true);

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 12));

        appsList = new LinearLayout(this);
        appsList.setOrientation(LinearLayout.VERTICAL);

        emptyView = new TextView(this);
        emptyView.setTextSize(14);
        emptyView.setTextColor(Ui.TEXT_2);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(Ui.dp(this, 32), Ui.dp(this, 48), Ui.dp(this, 32), Ui.dp(this, 48));
        emptyView.setText("加载中…");

        status = new TextView(this);
        status.setTextSize(12);
        status.setTextColor(Ui.TEXT_2);
        status.setPadding(Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4), 0);
        status.setVisibility(View.GONE);

        addBtn = Ui.pill(this, "＋ 添加应用", Ui.PRIMARY, 0xFFFFFFFF, 22f);
        addBtn.setTextSize(15);
        addBtn.setTypeface(Typeface.DEFAULT_BOLD);
        addBtn.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12));
        addBtn.setOnClickListener(v -> startActivityForResult(
                new Intent(this, AddAppActivity.class), REQ_ADD_APP));

        container.addView(appsList);
        container.addView(emptyView);
        container.addView(status);
        mainScroll.addView(container);
        mainScroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        box.addView(mainScroll);

        searchScroll = new ScrollView(this);
        searchContainer = new LinearLayout(this);
        searchContainer.setOrientation(LinearLayout.VERTICAL);
        searchContainer.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), Ui.dp(this, 12));
        searchScroll.addView(searchContainer);
        searchScroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        searchScroll.setVisibility(View.GONE);
        box.addView(searchScroll);

        LinearLayout.LayoutParams addParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        addParams.setMargins(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 16));
        addBtn.setLayoutParams(addParams);
        box.addView(addBtn);

        root = box;
        return box;
    }

    private LinearLayout buildSearchBox() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(Ui.dp(this, 16), Ui.dp(this, 6), Ui.dp(this, 16), Ui.dp(this, 4));

        EditText search = new EditText(this);
        search.setHint("搜索应用");
        search.setTextSize(14);
        search.setTextColor(Ui.TEXT);
        search.setHintTextColor(Ui.TEXT_2);
        search.setSingleLine(true);
        search.setBackground(Ui.round(Ui.CARD, 20f));
        search.setPadding(Ui.dp(this, 16), Ui.dp(this, 9), Ui.dp(this, 16), Ui.dp(this, 9));
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                scheduleSearch(s.toString());
            }
        });
        wrap.addView(search, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return wrap;
    }

    /** 后台线程解出应用行数据，主线程只做过滤和渲染。 */
    private void loadAppsAsync() {
        if (loading || root == null) {
            return;
        }
        loading = true;
        if (rows.isEmpty()) {
            showState("加载中…");
        }
        AppCatalog.load(this, entries -> {
            loading = false;
            if (isFinishing() || isDestroyed()) {
                return;
            }
            List<AppRow> loaded = new ArrayList<>(entries.size());
            for (AppCatalog.Entry e : entries) {
                loaded.add(new AppRow(e));
            }
            rows = loaded;
            renderSearchList("");
            renderAppsList();
            updateStatus();
        });
    }

    private void showState(String text) {
        if (appsList == null) {
            return;
        }
        appsList.removeAllViews();
        emptyView.setText(text);
        emptyView.setVisibility(View.VISIBLE);
    }

    private ScrollView mainScroll;
    private ScrollView searchScroll;
    private LinearLayout searchContainer;

    /** 图标懒加载：命中缓存立即画，否则后台解完回填。 */
    private void bindIcon(ImageView view, AppRow r) {
        if (r.entry == null) {
            return;
        }
        if (r.entry.icon != null) {
            view.setImageDrawable(r.entry.icon);
            return;
        }
        AppCatalog.loadIcon(this, r.entry, view::setImageDrawable);
    }

    /** 搜索框每敲一个字就重建全部行，改成 120ms 防抖合并。 */
    private void scheduleSearch(String raw) {
        pendingQuery = raw;
        mainHandler.removeCallbacks(searchTask);
        mainHandler.postDelayed(searchTask, 120L);
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(searchTask);
        super.onDestroy();
    }

    /** 搜索命中后在滚动区展示应用列表（点「设为目标」加入已添加列表并启动）。 */
    private void renderSearchList(String rawQuery) {
        if (isFinishing() || isDestroyed() || searchContainer == null) {
            return;
        }
        String q = rawQuery == null ? "" : rawQuery.trim().toLowerCase(java.util.Locale.ROOT);
        if (q.isEmpty()) {
            mainScroll.setVisibility(View.VISIBLE);
            searchScroll.setVisibility(View.GONE);
            return;
        }
        mainScroll.setVisibility(View.GONE);
        searchScroll.setVisibility(View.VISIBLE);
        searchContainer.removeAllViews();
        List<AppRow> visible = new ArrayList<>();
        for (AppRow r : rows) {
            if (r.label.toLowerCase(java.util.Locale.ROOT).contains(q)
                    || r.pkg.toLowerCase(java.util.Locale.ROOT).contains(q)) {
                visible.add(r);
            }
        }
        if (visible.isEmpty()) {
            searchContainer.addView(emptyHint("没有匹配的应用"));
        } else {
            searchContainer.addView(emptyHint("搜索结果：" + visible.size()));
            for (AppRow r : visible) {
                searchContainer.addView(buildSearchRow(r));
            }
        }
    }

    /** 搜索区顶部小字提示。 */
    private View emptyHint(String text) {
        TextView hint = new TextView(this);
        hint.setText(text);
        hint.setTextSize(12);
        hint.setTextColor(Ui.TEXT_2);
        hint.setPadding(Ui.dp(this, 4), Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 4));
        return hint;
    }

    /** 搜索行：点「设为目标」加入已添加列表并启动。 */
    private View buildSearchRow(final AppRow r) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setBackground(Ui.round(Ui.CARD, 16f));
        item.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
        item.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams itemParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        itemParams.bottomMargin = Ui.dp(this, 8);
        item.setLayoutParams(itemParams);

        ImageView icon = new ImageView(this);
        bindIcon(icon, r);
        LinearLayout.LayoutParams iconParams =
                new LinearLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 40));
        iconParams.rightMargin = Ui.dp(this, 12);
        icon.setLayoutParams(iconParams);
        item.addView(icon);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView name = new TextView(this);
        name.setText(r.label);
        name.setTextSize(15);
        name.setTextColor(Ui.TEXT);
        info.addView(name);

        TextView sub = new TextView(this);
        sub.setText(r.pkg + (HostApps.contains(this, r.pkg) ? "  ·  已添加" : ""));
        sub.setTextSize(11);
        sub.setTextColor(Ui.TEXT_2);
        info.addView(sub);
        item.addView(info);

        TextView add = Ui.pill(this, "设为目标", Ui.PRIMARY, 0xFFFFFFFF, 18f);
        add.setPadding(Ui.dp(this, 14), Ui.dp(this, 6), Ui.dp(this, 14), Ui.dp(this, 6));
        add.setOnClickListener(v -> addApp(r.pkg));
        item.addView(add);

        return item;
    }

    /** 已添加列表行：点「启动」自动切目标并拉起；长按可移除。 */
    private View buildRow(final AppRow r, boolean isTarget) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setBackground(Ui.round(Ui.CARD, 16f));
        item.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
        item.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams itemParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        itemParams.bottomMargin = Ui.dp(this, 8);
        item.setLayoutParams(itemParams);

        ImageView icon = new ImageView(this);
        bindIcon(icon, r);
        LinearLayout.LayoutParams iconParams =
                new LinearLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 40));
        iconParams.rightMargin = Ui.dp(this, 12);
        icon.setLayoutParams(iconParams);
        item.addView(icon);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView name = new TextView(this);
        name.setText(r.label);
        name.setTextSize(15);
        name.setTextColor(Ui.TEXT);
        info.addView(name);

        TextView sub = new TextView(this);
        sub.setText(r.pkg + (isTarget ? "  ·  当前目标" : ""));
        sub.setTextSize(11);
        sub.setTextColor(Ui.TEXT_2);
        info.addView(sub);
        item.addView(info);

        TextView open = Ui.pill(this, "启动", Ui.PRIMARY, 0xFFFFFFFF, 18f);
        open.setPadding(Ui.dp(this, 16), Ui.dp(this, 6), Ui.dp(this, 16), Ui.dp(this, 6));
        open.setOnClickListener(v -> launchApp(r.pkg));
        item.addView(open);

        item.setOnLongClickListener(v -> {
            showAppOptions(r.pkg);
            return true;
        });

        return item;
    }

    /** 长按已添加应用：移除 / 取消目标。 */
    private void removeApp(String pkg) {
        if (!HostApps.remove(this, pkg)) {
            return;
        }
        if (pkg.equals(CloneConfig.target())) {
            cancelTarget();
            return;
        }
        Toast.makeText(this, "已移除 " + pkg, Toast.LENGTH_SHORT).show();
        renderAppsList();
        updateStatus();
    }

    private AppRow findRow(String pkg) {
        if (pkg == null) {
            return null;
        }
        for (AppRow r : rows) {
            if (pkg.equals(r.pkg)) {
                return r;
            }
        }
        return null;
    }

    private void launchApp(String pkg) {
        selectTarget(pkg);
    }

    private void cancelTarget() {
        // 作废可能在等待中的切换，避免取消后又把旧目标拉起来。
        ++switchGeneration;
        if (!CloneConfig.setTarget(this, null)) {
            updateStatus();
            return;
        }
        resetTargetProcess();
        killTargetProcessAsync();
        Toast.makeText(this, "已取消目标", Toast.LENGTH_SHORT).show();
        renderAppsList();
        updateStatus();
    }

    private void selectTarget(final String pkg) {
        final int gen = ++switchGeneration;
        boolean changed = CloneConfig.setTarget(this, pkg);
        boolean stale = targetProcessStale(pkg);
        if (!changed && !stale) {
            Log.i(TAG, "target switch skipped: unchanged, process already owns it: " + pkg);
            launchTarget(pkg);
            return;
        }
        final long started = SystemClock.uptimeMillis();
        resetTargetProcess();
        renderAppsList();
        updateStatus();
        waitTargetGoneThenLaunch(pkg, started, gen);
    }

    /**
     * 正在跑的 {@code :target} 进程是否装载着别的目标。
     *
     * <p>只看 {@link CloneConfig} 不够：{@code addApp} 会先把目标改掉但不重启
     * 进程，之后点「启动」时 config 已经等于新目标（{@code changed=false}），
     * 旧进程里装载的却还是 A，launch 直接落进旧进程 → {@code target-changed}
     * 失败页，而且失败标记在该进程里不会自愈。落盘的 {@code LoadState}
     * （{@code :target} 写、主进程读）是进程内实际目标的唯一可靠来源。</p>
     */
    private boolean targetProcessStale(String pkg) {
        if (!isTargetProcessRunning()) {
            return false;
        }
        String[] st = LoadState.read(this);
        String loaded = st != null && st.length > 0 ? st[0] : null;
        if (loaded == null) {
            // 进程在跑却没有装载记录：状态不可信，按过期处理（清掉重来）。
            return true;
        }
        if (pkg.equals(loaded)) {
            return false;
        }
        Log.i(TAG, "target process stale: loaded=" + loaded + " wanted=" + pkg);
        return true;
    }

    /** 通知 {@code :target} 收尾退出；进程已死时广播是 no-op（动态 receiver）。 */
    private void resetTargetProcess() {
        try {
            if (!isTargetProcessRunning()) {
                return;
            }
            Intent reset = new Intent(TargetResetReceiver.ACTION_RESET)
                    .setPackage(getPackageName());
            sendBroadcast(reset, TargetResetReceiver.PERMISSION_RESET);
            Log.i(TAG, "target reset broadcast sent");
        } catch (Throwable t) {
            Log.w(TAG, "target reset broadcast failed", t);
        }
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) {
                am.killBackgroundProcesses(getPackageName());
            }
        } catch (Throwable t) {
            Log.w(TAG, "kill background after target switch failed", t);
        }
    }

    /** 兜底：同 uid 的兄弟进程可以直接 kill（广播没送达时用）。 */
    private int killTargetProcessByPid() {
        int killed = 0;
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am == null) {
                return 0;
            }
            String proc = getPackageName() + ":target";
            java.util.List<ActivityManager.RunningAppProcessInfo> procs =
                    am.getRunningAppProcesses();
            if (procs == null) {
                return 0;
            }
            for (ActivityManager.RunningAppProcessInfo info : procs) {
                if (info != null && proc.equals(info.processName)) {
                    Process.killProcess(info.pid);
                    killed++;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "pid kill failed", t);
        }
        if (killed > 0) {
            Log.i(TAG, "killed stale :target by pid: " + killed);
        }
        return killed;
    }

    /** 取消目标后不启动任何东西，但要确保旧进程真的退出。 */
    private void killTargetProcessAsync() {
        Thread t = new Thread(() -> {
            if (!waitTargetGone(2000L) && killTargetProcessByPid() > 0) {
                waitTargetGone(1000L);
            }
        }, "mm-target-kill");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 等旧 {@code :target} 退出（广播让位 → 到点 pid 兜底 → 仍不退则中止本次启动）。
     *
     * <p>旧进程没退出就投 launch，新目标会落进装载着 A 的进程，得到
     * {@code target-changed} 失败页，而且那个进程的 {@code sLoadFailed} 不会
     * 自愈——用户只能手动取消目标再重选。宁可让用户多按一次启动。</p>
     */
    private void waitTargetGoneThenLaunch(final String pkg, final long started,
            final int gen) {
        Thread t = new Thread(() -> {
            boolean gone = waitTargetGone(2000L);
            if (!gone && killTargetProcessByPid() > 0) {
                gone = waitTargetGone(1000L);
            }
            final boolean alive = !gone;
            final long waited = SystemClock.uptimeMillis() - started;
            mainHandler.post(() -> {
                if (gen != switchGeneration) {
                    Log.i(TAG, "target switch superseded: " + pkg);
                    return;
                }
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (alive) {
                    Log.w(TAG, "old :target still alive after " + waited + "ms, abort");
                    Toast.makeText(this, "旧实例未退出，请再点一次启动",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                Log.i(TAG, "old :target gone after " + waited + "ms");
                launchTarget(pkg);
            });
        }, "mm-target-switch");
        t.setDaemon(true);
        t.start();
    }

    /** 轮询 {@code :target} 是否已退出；超时返回 false。 */
    private boolean waitTargetGone(long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (SystemClock.uptimeMillis() < deadline) {
            if (!isTargetProcessRunning()) {
                return true;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return !isTargetProcessRunning();
            }
        }
        return !isTargetProcessRunning();
    }

    private boolean isTargetProcessRunning() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am == null) {
                return true;
            }
            java.util.List<ActivityManager.RunningAppProcessInfo> procs =
                    am.getRunningAppProcesses();
            if (procs == null) {
                return true;
            }
            String targetProcess = getPackageName() + ":target";
            for (ActivityManager.RunningAppProcessInfo info : procs) {
                if (info != null && targetProcess.equals(info.processName)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "query target process failed", t);
            return true;
        }
    }

    /**
     * 拉起目标并收尾。
     *
     * @return 是否已成功 handoff（调用方据此决定要不要继续渲染管理界面；失败时
     *         不能再 return，否则 Activity 没有 contentView，用户看到黑屏）
     */
    private boolean launchTarget(String target) {
        if (TextUtils.isEmpty(target)) {
            Toast.makeText(this, "请先选择目标应用", Toast.LENGTH_SHORT).show();
            return false;
        }
        Intent launch = getPackageManager().getLaunchIntentForPackage(target);
        VirtualPackageStore store = new VirtualPackageStore(this);
        if (store.isVirtual(target)) {
            ActivityInfo info = VirtualComponentResolver.launcher(store, target);
            launch = info != null ? new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClassName(target, info.name) : null;
        }
        if (launch == null || launch.getComponent() == null) {
            Toast.makeText(this, "找不到目标入口: " + target, Toast.LENGTH_LONG).show();
            return false;
        }
        try {
            Intent stub = IntentRedirector.redirect(this, launch);
            startActivity(stub);
            Log.i(TAG, "handoff to :target -> " + IntentRedirector.describe(launch));
            finish();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "handoff failed", t);
            Toast.makeText(this, "启动失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
            return false;
        }
    }

    /** 设置弹窗：自动启动 / 权限 / 诊断 / 刷新。 */
    private void showSettings() {
        final boolean auto = CloneConfig.autoLaunch();
        final boolean allFiles = Build.VERSION.SDK_INT >= 30
                ? Environment.isExternalStorageManager()
                : true;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Ui.dp(this, 24), Ui.dp(this, 16), Ui.dp(this, 24), Ui.dp(this, 8));

        CheckBox autoCheck = new CheckBox(this);
        autoCheck.setText("启动时自动进入目标");
        autoCheck.setChecked(auto);
        box.addView(autoCheck);

        TextView hint = new TextView(this);
        hint.setText(allFiles
                ? "所有文件访问: 已授予"
                : "所有文件访问: 未授予（点\"权限\"申请）");
        hint.setTextSize(12);
        hint.setTextColor(Ui.TEXT_2);
        box.addView(hint);

        TextView compatTitle = new TextView(this);
        compatTitle.setText("兼容（切换后需重启应用生效）");
        compatTitle.setTextSize(12);
        compatTitle.setTextColor(Ui.TEXT_2);
        compatTitle.setPadding(0, Ui.dp(this, 12), 0, 0);
        box.addView(compatTitle);

        CheckBox logcatCheck = compatCheck(box, "运行日志落盘", CompatFlags.KEY_LOGCAT);
        CheckBox crashCheck = compatCheck(box, "崩溃兜底", CompatFlags.KEY_CRASH_GUARD);
        CheckBox watchCheck = compatCheck(box, "主线程看门狗", CompatFlags.KEY_WATCHDOG);
        CheckBox installerCheck = compatCheck(box, "安装器钩子", CompatFlags.KEY_INSTALLER_HOOK);

        new AlertDialog.Builder(this)
                .setTitle("设置")
                .setView(box)
                .setPositiveButton("保存", (d, w) -> {
                    CloneConfig.setAutoLaunch(this, autoCheck.isChecked());
                    CompatFlags.set(this, CompatFlags.KEY_LOGCAT, logcatCheck.isChecked());
                    CompatFlags.set(this, CompatFlags.KEY_CRASH_GUARD, crashCheck.isChecked());
                    CompatFlags.set(this, CompatFlags.KEY_WATCHDOG, watchCheck.isChecked());
                    CompatFlags.set(this, CompatFlags.KEY_INSTALLER_HOOK, installerCheck.isChecked());
                    CompatFlags.invalidate();
                    updateStatus();
                })
                .setNegativeButton("权限", (d, w) -> requestTargetPermissions())
                .setNeutralButton("诊断", (d, w) -> showDiagnostics())
                .show();
    }

    private CheckBox compatCheck(LinearLayout box, String label, String key) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setChecked(CompatFlags.get(key));
        box.addView(cb);
        return cb;
    }

    private void requestTargetPermissions() {
        String target = CloneConfig.target();
        if (TextUtils.isEmpty(target)) {
            Toast.makeText(this, "请先选择目标应用", Toast.LENGTH_SHORT).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            try {
                startActivityForResult(new Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                                .setData(Uri.fromParts("package", getPackageName(), null)),
                        REQ_ALL_FILES);
            } catch (Throwable t) {
                Log.w(TAG, "open all-files settings failed", t);
            }
        }
        if (Build.VERSION.SDK_INT < 23) {
            Toast.makeText(this, "目标权限在安装时已授予（Android 5.x）",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            PackageManager pm = getPackageManager();
            PackageInfo targetInfo = pm.getPackageInfo(target,
                    PackageManager.GET_PERMISSIONS);
            PackageInfo hostInfo = pm.getPackageInfo(getPackageName(),
                    PackageManager.GET_PERMISSIONS);
            Set<String> host = new LinkedHashSet<>();
            if (hostInfo.requestedPermissions != null) {
                Collections.addAll(host, hostInfo.requestedPermissions);
            }
            List<String> request = new ArrayList<>();
            if (targetInfo.requestedPermissions != null) {
                for (String p : targetInfo.requestedPermissions) {
                    if (p != null && host.contains(p)
                            && checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                        request.add(p);
                    }
                }
            }
            if (request.isEmpty()) {
                Toast.makeText(this, "目标权限已全部授予，或有权限未在宿主清单声明",
                        Toast.LENGTH_LONG).show();
                return;
            }
            requestPermissions(request.toArray(new String[0]), REQ_PERMISSIONS);
        } catch (Throwable t) {
            Log.w(TAG, "request target permissions failed", t);
            Toast.makeText(this, "读取权限失败: " + t, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            int granted = 0;
            for (int r : grantResults) {
                if (r == PackageManager.PERMISSION_GRANTED) {
                    granted++;
                }
            }
            Toast.makeText(this, "已授予 " + granted + "/" + grantResults.length,
                    Toast.LENGTH_SHORT).show();
            updateStatus();
        }
    }

    private void updateStatus() {
        if (status == null) {
            return;
        }
        // 装载状态读 :target 落盘的文件（静态字段是 :target 进程私有的，
        // 主进程读到的是自己的初始值）。
        String[] st = com.minimundo.next.clone.LoadState.read(this);
        if (!"1".equals(st[1])) {
            status.setVisibility(View.GONE);
            return;
        }
        status.setText("上次失败[" + st[0] + "]: " + st[2]);
        status.setVisibility(View.VISIBLE);
    }

    private void showDiagnostics() {
        String target = CloneConfig.target();
        // 装载结果来自 :target 落盘文件（同 LoadState.updateStatus 注释）。
        String[] st = com.minimundo.next.clone.LoadState.read(this);
        StringBuilder b = new StringBuilder();
        b.append("MiniMundo Next 诊断\n")
                .append("目标: ").append(target != null ? target : "(未选择)").append('\n')
                .append("自动启动: ").append(CloneConfig.autoLaunch()).append('\n')
                .append("上次装载: ").append("1".equals(st[1]) ? "失败" : "成功")
                .append(" / ").append(st[0] != null ? st[0] : "无").append('\n')
                .append("上次失败: ").append(st[2] != null ? st[2] : "无").append('\n')
                .append("所有文件访问: ")
                .append(Build.VERSION.SDK_INT >= 30
                        && Environment.isExternalStorageManager()).append('\n')
                .append("设备: ").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL).append(" / SDK ").append(Build.VERSION.SDK_INT)
                .append('\n')
                .append("宿主: ").append(getPackageName()).append('\n')
                .append("进程: ").append(getApplicationInfo().processName != null
                        ? getApplicationInfo().processName : "?").append('\n')
                .append("引擎上下文: ").append(Engine.context() != null
                        ? "attached" : "未附加").append('\n');
        if (target != null) {
            Sandbox sandbox = Sandbox.of(this);
            String[] abis = Build.SUPPORTED_ABIS;
            String abi = abis != null && abis.length > 0 ? abis[0] : "?";
            b.append("沙箱根: ").append(sandbox.root()).append('\n')
                    .append("沙箱 lib: ").append(sandbox.libDir(abi)).append('\n');
        }
        String text = b.toString();
        new AlertDialog.Builder(this)
                .setTitle("诊断信息")
                .setMessage(text)
                .setPositiveButton("复制", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(
                            Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText(
                                "MiniMundo diagnostics", text));
                        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("运行日志", (d, w) -> showLogMenu())
                .setNegativeButton("关闭", null)
                .show();
    }

    private void showLogMenu() {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this)
                .setTitle("运行日志")
                .setItems(new String[]{"复制日志摘要", "导出日志 ZIP"}, (dialog, which) -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (which == 0) {
                        copyLogSummaryAsync();
                    } else {
                        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                                .addCategory(Intent.CATEGORY_OPENABLE)
                                .setType("application/zip")
                                .putExtra(Intent.EXTRA_TITLE,
                                        "MiniMundo-logs-" + System.currentTimeMillis() + ".zip");
                        try {
                            startActivityForResult(intent, REQ_EXPORT_LOGS);
                        } catch (Exception e) {
                            Log.w(TAG, "Cannot create log document", e);
                            showLogMessage("无法打开日志保存位置：" + e.getClass().getSimpleName());
                        }
                    }
                })
                .setNegativeButton("取消", (dialog, which) -> showLogMessage("已取消日志操作"))
                .setOnCancelListener(dialog -> showLogMessage("已取消日志操作"))
                .show();
    }

    private void copyLogSummaryAsync() {
        final Context app = getApplicationContext();
        showLogMessage("正在读取日志摘要…");
        new Thread(() -> {
            try {
                final String log = com.minimundo.next.core.LogCapture.collectTail(app, 24 * 1024);
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (log == null || log.isEmpty()) {
                        showLogMessage("暂无运行日志");
                        return;
                    }
                    try {
                        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm == null) {
                            showLogMessage("剪贴板不可用");
                            return;
                        }
                        cm.setPrimaryClip(ClipData.newPlainText("MiniMundo runtime log", log));
                        showLogMessage("已复制日志摘要（" + log.length() + " 字符）");
                    } catch (Exception e) {
                        Log.w(TAG, "Cannot copy log summary", e);
                        showLogMessage("复制日志失败：" + e.getClass().getSimpleName());
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "Cannot collect log summary", e);
                mainHandler.post(() -> showLogMessage("读取日志失败：" + e.getClass().getSimpleName()));
            }
        }, "mm-log-summary").start();
    }

    private void exportLogsAsync(Uri uri) {
        final Context app = getApplicationContext();
        showLogMessage("正在导出日志 ZIP…");
        new Thread(() -> {
            try {
                File[] files = app.getFilesDir().listFiles(file -> {
                    String name = file.getName();
                    return file.isFile() && !name.contains(".tmp")
                            && (name.startsWith("mm_crash") || name.startsWith("mm_runtime")
                            || name.startsWith("mm_last_crash"))
                            && name.matches(".*\\.log[0-9]*");
                });
                if (files == null) throw new IOException("Cannot list log directory");
                if (files.length == 0) {
                    mainHandler.post(() -> showLogMessage("暂无可导出的日志，保存位置可能已创建空文件"));
                    return;
                }
                long totalBytes = 0;
                try (OutputStream output = app.getContentResolver().openOutputStream(uri, "wt")) {
                    if (output == null) throw new IOException("Cannot open destination");
                    try (ZipOutputStream zip = new ZipOutputStream(output)) {
                        byte[] buffer = new byte[32 * 1024];
                        for (File file : files) {
                            try (FileInputStream input = new FileInputStream(file)) {
                                // Bound each entry to the opened file's size despite ongoing appends.
                                long remaining = input.getChannel().size();
                                zip.putNextEntry(new ZipEntry(file.getName()));
                                while (remaining > 0) {
                                    int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                                    if (read < 0) break;
                                    if (read == 0) throw new IOException("No progress reading " + file.getName());
                                    zip.write(buffer, 0, read);
                                    remaining -= read;
                                    totalBytes += read;
                                }
                                zip.closeEntry();
                            }
                        }
                    }
                }
                final String message = totalBytes == 0
                        ? "已导出日志 ZIP，但日志内容为空"
                        : "已导出日志 ZIP（" + files.length + " 个文件）";
                mainHandler.post(() -> showLogMessage(message));
            } catch (Exception e) {
                Log.w(TAG, "Cannot export log ZIP", e);
                mainHandler.post(() -> showLogMessage("日志导出失败："
                        + e.getClass().getSimpleName() + "，保存位置可能留有不完整文件"));
            }
        }, "mm-log-export").start();
    }

    private void showLogMessage(String message) {
        if (isFinishing() || isDestroyed()) return;
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private static final class AppRow {
        final String pkg;
        final String label;
        final AppCatalog.Entry entry;

        AppRow(AppCatalog.Entry entry) {
            this.entry = entry;
            this.pkg = entry.pkg;
            this.label = entry.label != null ? entry.label : entry.pkg;
        }
    }
}
