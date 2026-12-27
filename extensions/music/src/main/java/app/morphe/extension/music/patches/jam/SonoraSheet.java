package app.morphe.extension.music.patches.jam;

import static app.morphe.extension.shared.ui.Dim.dp;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import app.morphe.extension.music.settings.Settings;
import app.morphe.extension.music.shared.SheetButtons;
import app.morphe.extension.shared.settings.preference.SeekBarPreference;
import app.morphe.extension.shared.theme.ThemeUtils;
import app.morphe.extension.shared.ui.SheetBottomDialog;

/** The sheet behind the Sonora button: joining a session, and what can be done in one. */
final class SonoraSheet {
    private static final int GREEN = 0xFF3DDC84;
    private static final int AMBER = 0xFFFFB300;
    private static final int[] SLEEP = {0, 15, 30, 60, 90};
    private static final int OFFSET_RANGE = 3000;
    private static final int OFFSET_STEP = 50;

    private static SheetBottomDialog.SlideDialog active;

    private final Activity activity;
    private final SonoraSync sync = SonoraSync.INSTANCE;
    private final SonoraVolume pc = SonoraVolume.INSTANCE;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final LinearLayout body;
    private final LinearLayout footer;
    private final Runnable refresh = this::refresh;

    // which of the two views is built, and its parts that change while it is open
    private boolean inSession;
    private TextView joinStatus;
    private View dot;
    private TextView title;
    private TextView detail;
    private LinearLayout people;
    private List<SonoraClient.Member> shown;
    private TextView volumeLabel;
    private SeekBar volume;
    private Button mute;
    private boolean draggingVolume;
    private TextView sleepLabel;
    private final List<Button> sleepButtons = new ArrayList<>();

    static void show(Activity activity) {
        if (active != null && active.isShowing()) return;
        new SonoraSheet(activity);
    }

    private SonoraSheet(Activity activity) {
        this.activity = activity;
        LinearLayout sheet = SheetBottomDialog.createMainLayout(activity);
        sheet.setPadding(dp(20), 0, dp(20), dp(16));
        sheet.setFocusableInTouchMode(true);
        sheet.addView(SheetBottomDialog.createTitle(activity, "Sonora session"));
        ScrollView scroll = SheetBottomDialog.createCappedScrollView(activity, 65);
        body = column();
        scroll.addView(body);
        sheet.addView(scroll);
        footer = column();
        sheet.addView(footer);
        build();

        SheetBottomDialog.SlideDialog dialog = SheetBottomDialog.createSlideDialog(activity, sheet);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        }
        dialog.setOnKeyListener((closed, keyCode, event) -> SonoraKeys.handle(activity, event));
        dialog.setOnDismissListener(closed -> {
            handler.removeCallbacks(refresh);
            if (active == dialog) active = null;
        });
        active = dialog;
        dialog.show();
        sheet.requestFocus();
        if (sync.code() != null && Settings.SONORA_PC_VOLUME.get()) pc.refresh(null);
        refresh();
    }

    private void build() {
        body.removeAllViews();
        footer.removeAllViews();
        sleepButtons.clear();
        shown = null;
        volume = null;
        draggingVolume = false;
        inSession = sync.code() != null;
        if (inSession) buildSession();
        else buildJoin();
    }

    private void refresh() {
        handler.removeCallbacks(refresh);
        if (inSession != (sync.code() != null)) build();
        if (inSession) updateSession();
        else joinStatus.setText(sync.status());
        handler.postDelayed(refresh, 500);
    }

    private void buildJoin() {
        add(body, text("Enter the six-digit code shown in Sonora", 14, secondary(), Gravity.CENTER), 0);

        EditText input = new EditText(activity);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        input.setGravity(Gravity.CENTER);
        input.setTextSize(30);
        input.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        input.setLetterSpacing(0.3f);
        input.setHint("000000");
        input.setTextColor(ThemeUtils.getDialogTextColor());
        input.setHintTextColor(ThemeUtils.getDialogFaintColor());
        input.setBackground(rounded(ThemeUtils.getEditTextBackground(), 16));
        input.setPadding(dp(12), dp(14), dp(12), dp(14));
        add(body, input, 16);

        joinStatus = text("", 13, secondary(), Gravity.CENTER);
        add(body, joinStatus, 8);

        Button join = primary("Join", () -> {
            String code = input.getText().toString();
            if (code.length() == 6) {
                sync.join(code);
                refresh();
            } else {
                input.setError("Six digits");
            }
        });
        String last = Settings.SONORA_REMEMBER_CODE.get() ? Settings.SONORA_LAST_CODE.get() : "";
        if (last.matches("[0-9]{6}")) {
            SheetButtons.addRow(footer, dp(12), neutral("Rejoin " + last, () -> {
                sync.join(last);
                refresh();
            }), join);
        } else {
            SheetButtons.addRow(footer, dp(12), join);
        }
    }

    private void buildSession() {
        LinearLayout card = new LinearLayout(activity);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setBackground(rounded(ThemeUtils.getEditTextBackground(), 16));
        dot = new View(activity);
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dp(10), dp(10));
        dotParams.setMarginEnd(dp(14));
        card.addView(dot, dotParams);
        LinearLayout lines = column();
        title = text("", 16, ThemeUtils.getDialogTextColor(), Gravity.START);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        detail = text("", 13, secondary(), Gravity.START);
        lines.addView(title);
        lines.addView(detail);
        card.addView(lines, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        add(body, card, 0);

        heading("Here now");
        people = column();
        add(body, people, 0);

        heading("Playback");
        Switch remote = new Switch(activity);
        remote.setText("Remote mode");
        remote.setTextColor(ThemeUtils.getDialogTextColor());
        remote.setTextSize(15);
        remote.setMinHeight(dp(44));
        remote.setChecked(Settings.SONORA_REMOTE_MODE.get());
        remote.setOnCheckedChangeListener((view, checked) -> Settings.SONORA_REMOTE_MODE.save(checked));
        add(body, remote, 0);
        add(body, text("This phone stays silent and only controls the session", 12, secondary(),
                Gravity.START), 0);
        buildOffset();
        if (Settings.SONORA_PC_VOLUME.get()) buildVolume();
        buildSleep();

        SheetButtons.addRow(footer, dp(16), neutral("Leave session", () -> {
            sync.leave();
            refresh();
        }));
    }

    private void buildOffset() {
        int start = SeekBarPreference.clampToRange(Settings.SONORA_SYNC_OFFSET);
        TextView label = text(offsetText(start), 14, ThemeUtils.getDialogTextColor(), Gravity.START);
        add(body, label, 14);
        SeekBar bar = SheetBottomDialog.createSlider(activity);
        bar.setMax(2 * OFFSET_RANGE / OFFSET_STEP);
        bar.setProgress((start + OFFSET_RANGE) / OFFSET_STEP);
        bar.setOnSeekBarChangeListener(new Slid() {
            @Override
            public void onProgressChanged(SeekBar seek, int progress, boolean fromUser) {
                label.setText(offsetText(progress * OFFSET_STEP - OFFSET_RANGE));
            }

            @Override
            public void onStopTrackingTouch(SeekBar seek) {
                Settings.SONORA_SYNC_OFFSET.save(seek.getProgress() * OFFSET_STEP - OFFSET_RANGE);
            }
        });
        addSlider(bar);
    }

    private static String offsetText(int value) {
        return "Sync offset: " + (value > 0 ? "+" : "") + value + " ms";
    }

    private void buildVolume() {
        heading("PC");
        volumeLabel = text("", 14, ThemeUtils.getDialogTextColor(), Gravity.START);
        add(body, volumeLabel, 0);
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        volume = SheetBottomDialog.createSlider(activity);
        volume.setMax(100);
        volume.setOnSeekBarChangeListener(new Slid() {
            @Override
            public void onStartTrackingTouch(SeekBar seek) {
                draggingVolume = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seek) {
                draggingVolume = false;
                pc.set(seek.getProgress());
            }
        });
        row.addView(volume, new LinearLayout.LayoutParams(0, dp(40), 1));
        mute = neutral("Mute", () -> {
            if (pc.level() < 0) pc.refresh(null);
            else pc.toggleMute();
        });
        LinearLayout.LayoutParams muteParams = new LinearLayout.LayoutParams(dp(84), dp(40));
        muteParams.setMarginStart(dp(8));
        row.addView(mute, muteParams);
        add(body, row, 4);
    }

    private void buildSleep() {
        heading("Sleep timer");
        sleepLabel = text("", 12, secondary(), Gravity.START);
        LinearLayout row = new LinearLayout(activity);
        for (int minutes : SLEEP) {
            Button button = neutral(minutes == 0 ? "Off" : minutes + " min", () -> {
                sync.setSleep(minutes);
                refresh();
            });
            button.setTextSize(13);
            button.setPadding(0, 0, 0, 0);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(40), 1);
            if (minutes != SLEEP[SLEEP.length - 1]) params.setMarginEnd(dp(6));
            row.addView(button, params);
            sleepButtons.add(button);
        }
        add(body, row, 0);
        add(body, sleepLabel, 6);
    }

    private void updateSession() {
        boolean connected = sync.connected();
        dot.setBackground(rounded(connected ? GREEN : AMBER, 5));
        title.setText((connected ? "Connected to " : "Connecting to ") + sync.code());
        detail.setText(sync.status());

        List<SonoraClient.Member> members = sync.members();
        if (members != shown) {
            shown = members;
            people.removeAllViews();
            for (SonoraClient.Member member : members) addPerson(member);
            if (members.isEmpty()) {
                people.addView(text("Waiting for the session", 13, secondary(), Gravity.START));
            }
        }

        if (volume != null) {
            int level = pc.level();
            volumeLabel.setText(level < 0 ? pc.problem()
                    : "PC volume: " + level + "%" + (pc.muted() ? " (muted)" : ""));
            volume.setEnabled(level >= 0);
            if (level >= 0 && !draggingVolume) volume.setProgress(level);
            mute.setText(level < 0 ? "Retry" : pc.muted() ? "Unmute" : "Mute");
        }

        int chosen = sync.sleepMinutes();
        for (int i = 0; i < sleepButtons.size(); i++) {
            Button button = sleepButtons.get(i);
            boolean on = SLEEP[i] == chosen;
            button.setTextColor(on ? ThemeUtils.getOkButtonTextColor()
                    : ThemeUtils.getCancelOrNeutralButtonTextColor());
            button.setBackground(rounded(on ? ThemeUtils.getOkButtonBackgroundColor()
                    : ThemeUtils.getCancelOrNeutralButtonBackgroundColor(), 20));
        }
        long left = sync.sleepLeft() / 1000;
        sleepLabel.setText(left == 0 ? "Fades out and pauses everyone when it ends"
                : String.format(java.util.Locale.US, "Pausing in %d:%02d", left / 60, left % 60));
    }

    private void addPerson(SonoraClient.Member member) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(44));
        String name = member.name.trim();
        TextView face = text(name.isEmpty() ? "?"
                        : name.substring(0, name.offsetByCodePoints(0, 1)).toUpperCase(),
                14, ThemeUtils.getDialogTextColor(), Gravity.CENTER);
        face.setBackground(rounded(ThemeUtils.getDialogFaintColor(), 16));
        row.addView(face, new LinearLayout.LayoutParams(dp(32), dp(32)));
        TextView label = text(name, 15, ThemeUtils.getDialogTextColor(), Gravity.START);
        label.setSingleLine(true);
        LinearLayout.LayoutParams labelParams =
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        labelParams.setMarginStart(dp(12));
        row.addView(label, labelParams);
        boolean you = member.id.equals(sync.you());
        String tag = you && member.host ? "You, host" : you ? "You" : member.host ? "Host" : "";
        row.addView(text(tag, 12, secondary(), Gravity.END));
        people.addView(row);
    }

    private void heading(String label) {
        TextView view = text(label.toUpperCase(), 12, secondary(), Gravity.START);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setLetterSpacing(0.08f);
        add(body, view, 20);
        ((LinearLayout.LayoutParams) view.getLayoutParams()).bottomMargin = dp(6);
    }

    private void addSlider(SeekBar bar) {
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40));
        body.addView(bar, params);
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private static void add(LinearLayout parent, View view, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(top);
        parent.addView(view, params);
    }

    private TextView text(String value, int size, int color, int gravity) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setGravity(gravity);
        return view;
    }

    private static int secondary() {
        return ThemeUtils.getDialogSecondaryTextColor();
    }

    private static GradientDrawable rounded(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private Button primary(String label, Runnable action) {
        return SheetButtons.create(activity, label, ThemeUtils.getOkButtonTextColor(),
                ThemeUtils.getOkButtonBackgroundColor(), action);
    }

    private Button neutral(String label, Runnable action) {
        return SheetButtons.create(activity, label, ThemeUtils.getCancelOrNeutralButtonTextColor(),
                ThemeUtils.getCancelOrNeutralButtonBackgroundColor(), action);
    }

    /** A slider listener with only the parts that are needed overridden. */
    private abstract static class Slid implements SeekBar.OnSeekBarChangeListener {
        @Override
        public void onProgressChanged(SeekBar seek, int progress, boolean fromUser) {
        }

        @Override
        public void onStartTrackingTouch(SeekBar seek) {
        }

        @Override
        public void onStopTrackingTouch(SeekBar seek) {
        }
    }
}
