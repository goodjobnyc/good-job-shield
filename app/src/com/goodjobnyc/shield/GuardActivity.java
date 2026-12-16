package com.goodjobnyc.shield;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Full-screen warning shown by the installer guard over the system
 * installer. Modes: red / yellow (known suspicious file, with reasons),
 * caution (file Shield has never checked).
 */
public class GuardActivity extends Activity {
    private String mode = "caution";
    private boolean dark;
    private int bg, surface, text, muted, border;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mode = getIntent().getStringExtra("mode");
        if (mode == null) mode = "caution";
        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        bg = dark ? Color.rgb(16, 18, 20) : Color.rgb(247, 248, 250);
        surface = dark ? Color.rgb(28, 31, 35) : Color.WHITE;
        text = dark ? Color.rgb(240, 242, 245) : Color.rgb(20, 24, 28);
        muted = dark ? Color.rgb(160, 168, 178) : Color.rgb(96, 106, 118);
        border = dark ? Color.rgb(52, 58, 66) : Color.rgb(222, 226, 232);
        if ("caution".equals(mode)) showCaution();
        else showWarning();
    }

    private String tr(String ru) { return MainActivity.tr(this, ru); }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private TextView tv(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(tr(s));
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout rootLayout() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(bg);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(36), dp(20), dp(24));
        scroll.addView(root);
        setContentView(scroll);
        return root;
    }

    private Button primaryButton(String label, int color) {
        Button b = new Button(this);
        b.setText(tr(label));
        b.setTextSize(17);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Color.WHITE);
        b.setBackground(rounded(color, 16));
        b.setAllCaps(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(60));
        lp.topMargin = dp(22);
        b.setLayoutParams(lp);
        return b;
    }

    private Button ghostButton(String label) {
        Button b = new Button(this);
        b.setText(tr(label));
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(text);
        GradientDrawable g = rounded(surface, 16);
        g.setStroke(dp(1), border);
        b.setBackground(g);
        b.setAllCaps(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        lp.topMargin = dp(12);
        b.setLayoutParams(lp);
        return b;
    }

    private void header(LinearLayout root, int color, String title, String sub) {
        TextView brand = tv("🛡  GOOD JOB Shield", 16, text, true);
        root.addView(brand);
        TextView shield = tv("🛡", 60, color, true);
        shield.setGravity(Gravity.CENTER);
        shield.setPadding(0, dp(26), 0, dp(4));
        root.addView(shield);
        TextView vt = tv(title, 26, color, true);
        vt.setGravity(Gravity.CENTER);
        root.addView(vt);
        TextView vs = tv(sub, 16, muted, false);
        vs.setGravity(Gravity.CENTER);
        vs.setPadding(dp(8), dp(8), dp(8), dp(8));
        vs.setLineSpacing(0, 1.25f);
        root.addView(vs);
    }

    private void showWarning() {
        boolean red = "red".equals(mode);
        int color = red ? Color.rgb(217, 45, 32) : Color.rgb(220, 138, 3);
        String label = getIntent().getStringExtra("label");
        String file = getIntent().getStringExtra("file");
        String reasons = getIntent().getStringExtra("reasons");

        LinearLayout root = rootLayout();
        header(root, color, red ? "НЕ УСТАНАВЛИВАТЬ" : "ОСТОРОЖНО",
                red ? "Shield уже проверял этот файл. Это вредоносный или очень опасный файл."
                    : "Shield уже проверял этот файл. Он подозрительный.");

        if (label != null && !label.isEmpty()) {
            TextView name = tv(label, 18, text, true);
            name.setGravity(Gravity.CENTER);
            name.setPadding(0, dp(6), 0, 0);
            root.addView(name);
        }
        if (file != null && !file.isEmpty() && !file.equals(label)) {
            TextView fn = tv(file, 14, muted, false);
            fn.setGravity(Gravity.CENTER);
            root.addView(fn);
        }
        if (reasons != null && !reasons.isEmpty()) {
            int shown = 0;
            for (String reason : reasons.split("\n")) {
                if (reason.trim().isEmpty() || shown++ >= 6) continue;
                TextView item = tv((red ? "✕  " : "!  ") + reason.trim(), 15, text, false);
                item.setPadding(dp(4), dp(7), dp(4), dp(7));
                item.setLineSpacing(0, 1.2f);
                root.addView(item);
            }
        }

        Button no = primaryButton("Не устанавливать", color);
        no.setOnClickListener(v -> goHome());
        root.addView(no);
        Button yes = ghostButton("Всё равно продолжить");
        yes.setOnClickListener(v -> finish());
        root.addView(yes);
    }

    private void showCaution() {
        int color = Color.rgb(220, 138, 3);
        LinearLayout root = rootLayout();
        header(root, color, "ОСТОРОЖНО",
                "Shield не проверял этот файл. Проверьте его перед установкой — это займёт несколько секунд.");

        Button check = primaryButton("Открыть Shield и проверить", Color.rgb(18, 128, 92));
        check.setOnClickListener(v -> {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(i);
            finish();
        });
        root.addView(check);
        Button cont = ghostButton("Продолжить установку");
        cont.setOnClickListener(v -> finish());
        root.addView(cont);
    }

    private void goHome() {
        Intent home = new Intent(Intent.ACTION_MAIN);
        home.addCategory(Intent.CATEGORY_HOME);
        home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(home);
        finish();
    }

    @Override
    public void onBackPressed() {
        // Back on a red/yellow warning means "do not install": leave the
        // installer behind. On caution it simply returns to the installer.
        if ("caution".equals(mode)) finish();
        else goHome();
    }
}
