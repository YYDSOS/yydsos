package com.minimundo.next.host;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** 虚拟定位：不传 pkg 时编辑全局坐标，传了 pkg 就编辑这个应用的覆盖值。 */
public class LocationActivity extends Activity {

    public static final String EXTRA_PKG = "pkg";
    public static final String EXTRA_LABEL = "label";

    private static final int REQ_LOCATION = 41;

    private String pkg;
    private CheckBox enabled;
    private EditText latBox;
    private EditText lngBox;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        pkg = getIntent().getStringExtra(EXTRA_PKG);
        setContentView(buildUI());
        fill();
    }

    private View buildUI() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 20), Ui.dp(this, 6));

        TextView back = Ui.pill(this, "返回", Ui.CHIP, Ui.TEXT, 16f);
        back.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        back.setOnClickListener(v -> finish());
        header.addView(back);

        TextView title = new TextView(this);
        title.setText(pkg == null ? "虚拟定位" : "虚拟定位 · " + label());
        title.setTextSize(18);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Ui.TEXT);
        title.setPadding(Ui.dp(this, 14), 0, 0, 0);
        header.addView(title);
        root.addView(header);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 16));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.round(Ui.CARD, 16f));
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));

        enabled = new CheckBox(this);
        enabled.setText(pkg == null ? "对容器内所有应用生效" : "对这个应用生效");
        enabled.setTextColor(Ui.TEXT);
        enabled.setTextSize(14);
        card.addView(enabled);

        card.addView(label("纬度"));
        latBox = numberBox("39.908722");
        card.addView(latBox);

        card.addView(label("经度"));
        lngBox = numberBox("116.397499");
        card.addView(lngBox);

        TextView hint = new TextView(this);
        hint.setText("坐标系为 WGS-84。保存后杀掉目标应用重新打开生效；"
                + "系统 LocationManager 与自绘地图 SDK 均生效，"
                + "经 GMS 融合定位的坐标暂不接管。");
        hint.setTextSize(11);
        hint.setTextColor(Ui.TEXT_2);
        hint.setPadding(0, Ui.dp(this, 10), 0, 0);
        card.addView(hint);

        box.addView(card);

        TextView save = Ui.pill(this, "保存", Ui.PRIMARY, 0xFFFFFFFF, 22f);
        save.setTextSize(15);
        save.setTypeface(Typeface.DEFAULT_BOLD);
        save.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12));
        LinearLayout.LayoutParams saveParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        saveParams.topMargin = Ui.dp(this, 14);
        save.setLayoutParams(saveParams);
        save.setOnClickListener(v -> save());
        box.addView(save);

        if (pkg != null) {
            TextView reset = Ui.pill(this, "清除该应用的覆盖，改用全局坐标", Ui.CHIP, Ui.TEXT, 22f);
            reset.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12));
            LinearLayout.LayoutParams resetParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            resetParams.topMargin = Ui.dp(this, 8);
            reset.setLayoutParams(resetParams);
            reset.setOnClickListener(v -> {
                SimStore.clearApp(LocationActivity.this, pkg);
                toast("已清除");
                finish();
            });
            box.addView(reset);
        }

        scroll.addView(box);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private void fill() {
        if (pkg == null) {
            enabled.setChecked(SimStore.globalOn(this));
            latBox.setText(String.valueOf(SimStore.globalLat(this)));
            lngBox.setText(String.valueOf(SimStore.globalLng(this)));
        } else {
            boolean override = SimStore.all(this).containsKey("pkg:" + pkg);
            enabled.setChecked(override ? SimStore.appOn(this, pkg) : SimStore.globalOn(this));
            latBox.setText(String.valueOf(SimStore.effectiveLat(this, pkg)));
            lngBox.setText(String.valueOf(SimStore.effectiveLng(this, pkg)));
        }
    }

    private void save() {
        double lat;
        double lng;
        try {
            lat = Double.parseDouble(latBox.getText().toString().trim());
            lng = Double.parseDouble(lngBox.getText().toString().trim());
        } catch (Throwable t) {
            toast("经纬度格式不对");
            return;
        }
        if (lat < -90d || lat > 90d) {
            toast("纬度要在 -90 到 90 之间");
            return;
        }
        if (lng < -180d || lng > 180d) {
            toast("经度要在 -180 到 180 之间");
            return;
        }
        boolean on = enabled.isChecked();
        if (pkg == null) {
            SimStore.saveGlobal(this, on, lat, lng);
        } else {
            SimStore.saveApp(this, pkg, on, lat, lng);
        }
        if (on) {
            requestLocationPermission();
        }
        toast("已保存");
        finish();
    }

    /** 目标应用在容器内走宿主的定位权限，宿主未授权时目标侧会直接被拒。 */
    private void requestLocationPermission() {
        if (Build.VERSION.SDK_INT < 23) {
            return;
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
            }, REQ_LOCATION);
        } catch (Throwable ignored) {
        }
    }

    private String label() {
        String l = getIntent().getStringExtra(EXTRA_LABEL);
        return l == null || l.length() == 0 ? pkg : l;
    }

    private TextView label(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTextColor(Ui.TEXT_2);
        tv.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
        return tv;
    }

    private EditText numberBox(String hint) {
        EditText box = new EditText(this);
        box.setHint(hint);
        box.setTextSize(15);
        box.setTextColor(Ui.TEXT);
        box.setHintTextColor(Ui.TEXT_2);
        box.setSingleLine(true);
        box.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL
                | InputType.TYPE_NUMBER_FLAG_SIGNED);
        box.setBackground(Ui.round(Ui.CHIP, 12f));
        box.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        return box;
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
