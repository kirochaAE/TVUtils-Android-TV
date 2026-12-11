package com.tvutils.tvlauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.text.Collator;
import java.util.ArrayList;
import java.util.List;

/** A TV-only home screen. Android owns the default-home choice. */
public final class HomeActivity extends Activity {
    private static final String HOME_PREFERENCES = "home_preferences";
    private static final String PRESET_ID_KEY = "preset_id";
    private static final int SIDE_PADDING_DP = 36;
    private static final int MIN_APP_CELL_DP = 124;

    private SharedPreferences preferences;
    private HomePreset preset;
    private Button themeButton;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = getSharedPreferences(HOME_PREFERENCES, MODE_PRIVATE);
        preset = HomePreset.fromId(preferences.getString(PRESET_ID_KEY, null));
        render();
    }

    private void render() {
        // TODO(launcher-v2): Apply user wallpaper and tile placement through the Home preset.
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(preset.canvas);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(SIDE_PADDING_DP), dp(30), dp(SIDE_PADDING_DP), dp(28));
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = label("TVUtils Home", 32, preset.ink);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setAccessibilityHeading(true);
        content.addView(title);
        content.addView(label("Choose an app or manage your home screen.", 17, preset.muted));

        LinearLayout actions = new LinearLayout(this);
        actions.setBaselineAligned(false);
        addTile(actions, "Change home app", () -> open(new Intent(Settings.ACTION_HOME_SETTINGS)));
        addTile(actions, "TV settings", () -> open(new Intent(Settings.ACTION_SETTINGS)));
        themeButton = addTile(actions, "Theme: " + preset.title, this::showThemePicker);
        LinearLayout.LayoutParams actionsSize = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionsSize.topMargin = dp(18);
        actionsSize.bottomMargin = dp(12);
        content.addView(actions, actionsSize);

        TextView apps = label("Apps", 21, preset.ink);
        apps.setAccessibilityHeading(true);
        content.addView(apps);
        addApps(content);
        setContentView(scroll);
    }

    private void showThemePicker() {
        HomePreset[] choices = HomePreset.values();
        CharSequence[] titles = new CharSequence[choices.length];
        for (int i = 0; i < choices.length; i++) {
            titles[i] = choices[i].title;
        }
        int checked = preset.ordinal();
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Home theme")
                .setSingleChoiceItems(titles, checked, (picker, which) -> {
                    HomePreset selected = choices[which];
                    if (preset != selected) {
                        preset = selected;
                        preferences.edit().putString(PRESET_ID_KEY, preset.id).apply();
                        render();
                    }
                    picker.dismiss();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialog.setOnDismissListener(picker -> themeButton.requestFocus());
        dialog.show();
        dialog.getListView().requestFocus();
        dialog.getListView().setSelection(checked);
    }

    private void addApps(LinearLayout content) {
        Intent query = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        List<ResolveInfo> entries = new ArrayList<>(getPackageManager().queryIntentActivities(query, 0));
        entries.removeIf(entry -> getPackageName().equals(entry.activityInfo.packageName));
        Collator labels = Collator.getInstance();
        entries.sort((left, right) -> labels.compare(
                left.loadLabel(getPackageManager()).toString(),
                right.loadLabel(getPackageManager()).toString()));
        if (entries.isEmpty()) {
            content.addView(label("No TV apps are available.", 17, preset.muted));
            return;
        }
        int usableWidth = getResources().getConfiguration().screenWidthDp - 2 * SIDE_PADDING_DP;
        int columns = Math.max(1, Math.min(preset.columns, usableWidth / MIN_APP_CELL_DP));
        LinearLayout row = null;
        for (int i = 0; i < entries.size(); i++) {
            if (i % columns == 0) {
                row = new LinearLayout(this);
                row.setBaselineAligned(false);
                row.setWeightSum(columns);
                content.addView(row);
            }
            ResolveInfo entry = entries.get(i);
            Intent launch = new Intent(query).setClassName(
                    entry.activityInfo.packageName, entry.activityInfo.name);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            addTile(row, entry.loadLabel(getPackageManager()), () -> open(launch));
        }
    }

    private void open(Intent intent) {
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException exception) {
            Toast.makeText(this, "This action is not available on this TV.", Toast.LENGTH_SHORT).show();
        }
    }

    private Button addTile(LinearLayout row, CharSequence text, Runnable action) {
        Button tile = new Button(this);
        tile.setText(text);
        tile.setAllCaps(false);
        tile.setTextSize(16);
        tile.setTextColor(preset.ink);
        tile.setMaxLines(2);
        tile.setEllipsize(TextUtils.TruncateAt.END);
        tile.setFocusable(true);
        tile.setBackground(tileBackground());
        tile.setBackgroundTintList(null);
        tile.setPadding(dp(10), dp(4), dp(10), dp(4));
        tile.setOnClickListener(view -> action.run());
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, dp(58), 1);
        size.setMargins(dp(4), dp(4), dp(4), dp(4));
        row.addView(tile, size);
        return tile;
    }

    private TextView label(String content, int size, int color) {
        TextView text = new TextView(this);
        text.setText(content);
        text.setTextSize(size);
        text.setTextColor(color);
        return text;
    }

    private StateListDrawable tileBackground() {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, tileShape(preset.accent));
        states.addState(new int[]{}, tileShape(preset.tile));
        return states;
    }

    private GradientDrawable tileShape(int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(preset.tile);
        shape.setCornerRadius(dp(12));
        shape.setStroke(dp(2), stroke);
        return shape;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
