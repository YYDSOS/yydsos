package com.minimundo.next.clone;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.minimundo.next.host.LauncherActivity;

/**
 * 清单占坑 Activity。正常路径下事务桥把它换成目标 Activity；走到这里说明
 * 事务桥没有完成换绑（目标装载失败、入口解析失败或事务结构不兼容）。
 * 此时把失败原因显示出来，并提供切换目标/复制诊断的入口，避免只剩一个闪退空壳。
 */
public class CloneStubActivity extends Activity {

    private static final String TAG = "MiniMundoNext";

    /**
     * re-dispatch 防重入标记。真实 Intent 经 AmHook 重定向后会整体拷贝 extras，
     * 二次落进壳时该标记仍在——swap 再失败也不重发，直接进失败页，
     * 避免壳/重定向无限循环。
     */
    private static final String EXTRA_REDISPATCHED = "mm.clone.redispatched";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent inbound = getIntent();
        // 事务桥主动拦截的两种形态：残留启动（上一个目标）与自退出循环
        // （同组件连续重启）。都直接进失败页，且不 re-dispatch——重发只会
        // 把问题再演一遍。
        if (inbound.getBooleanExtra(IntentRedirector.EXTRA_LAUNCH_THROTTLED, false)) {
            showFailure("目标启动后自行退出（连续多次），已停止自动重启。"
                    + "\n可从主页重新启动，或更换目标后重试。");
            return;
        }
        if (inbound.getBooleanExtra(IntentRedirector.EXTRA_LAUNCH_STALE, false)) {
            showFailure("本次启动属于上一个目标（已切换目标），已忽略。");
            return;
        }
        String failure = CloneRuntime.failureMessage();
        Intent real = null;
        if (failure == null) {
            try {
                real = IntentRedirector.extractRealIntent(inbound);
            } catch (Throwable t) {
                failure = "intent: " + t;
            }
        }
        if (failure == null && real != null && real.getComponent() != null) {
            // 残留启动兜底：壳自己也能判出 real 指向旧目标（事务桥被 ROM
            // 绕过时的最后一道防线）。
            String configured = CloneConfig.target();
            String realPkg = real.getComponent().getPackageName();
            if (configured != null && !configured.equals(realPkg)) {
                showFailure("启动请求来自上一个目标 " + realPkg
                        + "（当前目标 " + configured + "），已忽略。");
                return;
            }
        }
        if (failure == null && real != null && real.getComponent() != null
                && !IntentRedirector.isStubIntent(real)
                && !inbound.getBooleanExtra(EXTRA_REDISPATCHED, false)) {
            // 事务桥已还原但当前壳仍被创建：通常是 ROM 绕过了 H 事务，
            // 用真实 Intent 再走一次普通启动，避免用户卡在空壳。
            Log.w(TAG, "stub ran with real intent, re-dispatch to bridge");
            try {
                Intent again = new Intent(real);
                again.putExtra(EXTRA_REDISPATCHED, true);
                startActivity(again);
                finish();
                return;
            } catch (Throwable t) {
                failure = "re-dispatch: " + t;
            }
        }
        showFailure(failure != null ? failure : "目标启动事务未完成");
    }

    private void showFailure(String failure) {
        String target = CloneConfig.target();
        String detail = "目标: " + (target != null ? target : "(未选择)")
                + "\n进程: " + ActivityThreadCompat.processName()
                + "\n失败: " + failure
                + "\n\n可尝试切换目标，或复制诊断信息反馈。";
        Log.e(TAG, detail);

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(32), dp(24), dp(24));
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("目标启动失败");
        title.setTextSize(22);
        title.setTextColor(Color.BLACK);
        title.setGravity(Gravity.START);
        root.addView(title, matchWrap());

        TextView body = new TextView(this);
        body.setText(detail);
        body.setTextSize(14);
        body.setTextColor(Color.DKGRAY);
        body.setPadding(0, dp(16), 0, dp(20));
        body.setTextIsSelectable(true);
        root.addView(body, matchWrap());

        Button pick = new Button(this);
        pick.setText("选择其他应用");
        pick.setOnClickListener(v -> {
            Intent intent = new Intent(this, LauncherActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivity(intent);
            finish();
        });
        root.addView(pick, matchWrap());

        Button copy = new Button(this);
        copy.setText("复制诊断信息");
        copy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(
                    Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("MiniMundo diagnostics", detail));
                Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
            }
        });
        root.addView(copy, matchWrap());

        Button exit = new Button(this);
        exit.setText("退出");
        exit.setOnClickListener(v -> finishAffinity());
        root.addView(exit, matchWrap());

        setContentView(scroll);
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    public static class Stub1 extends CloneStubActivity {
    }

    public static class Stub2 extends CloneStubActivity {
    }

    public static class Stub3 extends CloneStubActivity {
    }

    public static class Stub4 extends CloneStubActivity {
    }

    public static class Stub5 extends CloneStubActivity {
    }

    public static class Stub6 extends CloneStubActivity {
    }

    public static class Stub7 extends CloneStubActivity {
    }
}
