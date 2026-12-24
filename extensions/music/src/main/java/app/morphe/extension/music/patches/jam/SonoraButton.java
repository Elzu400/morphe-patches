package app.morphe.extension.music.patches.jam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.text.InputFilter;
import android.text.InputType;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.EditText;

import java.lang.ref.WeakReference;

import app.morphe.extension.music.shared.PlayerActionBar;
import app.morphe.extension.shared.ResourceType;
import app.morphe.extension.shared.ResourceUtils;

/**
 * A "Sonora" chip at the start of the player's button row. The row is a Litho list that takes no
 * extra items, so the list gets room as padding and the chip is drawn there.
 */
@SuppressWarnings("unused")
public final class SonoraButton {
    private static WeakReference<ViewGroup> attached = new WeakReference<>(null);

    /** Injection point. */
    public static void install(Activity activity) {
        activity.getWindow().getDecorView().getViewTreeObserver()
                .addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        attach(activity);
                    }
                });
    }

    private static void attach(Activity activity) {
        if (!JamUI.enabled()) return;
        int id = ResourceUtils.getIdentifier(ResourceType.ID, "video_action_bar");
        if (id == 0 || !(activity.findViewById(id) instanceof ViewGroup bar)) return;
        ViewGroup list = PlayerActionBar.findItemsHost(bar);
        if (list == null || list == attached.get()) return;
        attached = new WeakReference<>(list);

        float density = activity.getResources().getDisplayMetrics().density;
        int width = Math.round(92 * density);
        Chip chip = new Chip(list, width, density);
        list.setClipToPadding(false);
        list.setPadding(list.getPaddingLeft() + width, list.getPaddingTop(),
                list.getPaddingRight(), list.getPaddingBottom());
        list.getOverlay().add(chip);
        list.scrollBy(-width, 0);
        list.setOnTouchListener(new View.OnTouchListener() {
            private boolean pressed;

            @Override
            public boolean onTouch(View view, MotionEvent event) {
                boolean inside = chip.contains(event.getX(), event.getY());
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) pressed = inside;
                if (!pressed) return false;
                if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                    pressed = false;
                    if (inside) open(view.getContext());
                }
                return true;
            }
        });
    }

    private static void open(Context context) {
        SonoraSync sync = SonoraSync.INSTANCE;
        AlertDialog.Builder dialog = new AlertDialog.Builder(context,
                android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Sonora session");
        String code = sync.code();
        if (code != null) {
            dialog.setMessage(code + "\n" + sync.status())
                    .setPositiveButton("Leave", (d, which) -> sync.leave())
                    .setNegativeButton("Close", null)
                    .show();
            return;
        }
        EditText input = new EditText(context);
        input.setHint("Six-digit code");
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        if (!sync.status().isEmpty()) dialog.setMessage(sync.status());
        dialog.setView(input)
                .setPositiveButton("Join", (d, which) -> {
                    String entered = input.getText().toString();
                    if (entered.length() == 6) sync.join(entered);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static final class Chip extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF area = new RectF();
        private final ViewGroup list;
        private final int width;
        private final float density;

        Chip(ViewGroup list, int width, float density) {
            this.list = list;
            this.width = width;
            this.density = density;
            setBounds(0, 0, 1, 1);
        }

        /** Places the chip just before the first button, so it scrolls with the row. */
        private boolean place() {
            View first = null;
            for (int i = 0; i < list.getChildCount(); i++) {
                View child = list.getChildAt(i);
                if (first == null || child.getLeft() < first.getLeft()) first = child;
            }
            if (first == null || first.getHeight() == 0) return false;
            float height = Math.min(36 * density, first.getHeight());
            float top = first.getTop() + (first.getHeight() - height) / 2;
            float left = first.getLeft() - width + 4 * density;
            area.set(left, top, left + width - 8 * density, top + height);
            return true;
        }

        boolean contains(float x, float y) {
            return place() && area.contains(x, y);
        }

        @Override
        public void draw(Canvas canvas) {
            if (!place()) return;
            paint.setColor(0x1affffff);
            canvas.drawRoundRect(area, area.height() / 2, area.height() / 2, paint);
            paint.setColor(0xffffffff);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(13 * density);
            paint.setFakeBoldText(true);
            canvas.drawText("Sonora", area.centerX(),
                    area.centerY() - (paint.ascent() + paint.descent()) / 2, paint);
        }

        @Override
        public void setAlpha(int alpha) {
        }

        @Override
        public void setColorFilter(ColorFilter filter) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
