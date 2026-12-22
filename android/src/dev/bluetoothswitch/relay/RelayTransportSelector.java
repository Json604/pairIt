package dev.bluetoothswitch.relay;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import java.util.function.Consumer;

/**
 * Four-way transport mode selector on the main Connect card:
 * Auto (BLE -> Wi-Fi), Auto (Wi-Fi -> BLE), BLE only, Wi-Fi only.
 */
final class RelayTransportSelector extends FrameLayout {
    private static final TransportMode[] MODES = TransportMode.values();
    private final Button[] buttons = new Button[MODES.length];
    private final View indicator;
    private TransportMode selectedMode = TransportMode.AUTO;
    private float targetX = Float.NaN;

    RelayTransportSelector(Context c, Consumer<TransportMode> onSelect) {
        super(c);
        setBackground(shape(0xffeaeaea, 16));
        indicator = new View(c);
        indicator.setBackground(shape(0xff111111, 12));
        LayoutParams highlight = new LayoutParams(0, dp(44));
        highlight.setMargins(dp(4), dp(4), 0, 0);
        addView(indicator, highlight);

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(4), dp(4), dp(4), dp(4));
        for (int i = 0; i < MODES.length; i++) {
            final TransportMode mode = MODES[i];
            Button b = new Button(c);
            b.setAllCaps(false);
            b.setGravity(Gravity.CENTER);
            b.setIncludeFontPadding(false);
            b.setMinimumWidth(0);
            b.setMinWidth(0);
            b.setMinimumHeight(dp(44));
            b.setMinHeight(dp(44));
            b.setPadding(dp(2), dp(3), dp(2), dp(3));
            b.setLineSpacing(dp(1), 1f);
            b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            b.setBackgroundColor(Color.TRANSPARENT);
            b.setStateListAnimator(null);
            GlassUI.pressFeedback(b);
            b.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                onSelect.accept(mode);
            });
            buttons[i] = b;
            row.addView(b, new LinearLayout.LayoutParams(0, -2, 1f));
        }
        addView(row, new LayoutParams(-1, -2));
        addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) {
                select(selectedMode, false);
            }
        });
        select(TransportMode.AUTO, false);
    }

    private int dp(int n) {
        return RelayComponents.dp(getContext(), n);
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }

    void select(TransportMode mode, boolean animate) {
        TransportMode resolved = mode == null ? TransportMode.AUTO : mode;
        selectedMode = resolved;
        int selectedIndex = resolved.ordinal();
        for (int i = 0; i < MODES.length; i++) {
            boolean active = i == selectedIndex;
            styleButton(buttons[i], MODES[i], active);
        }
        if (getWidth() == 0) return;
        int pad = dp(8);
        int width = Math.max(0, (getWidth() - pad) / MODES.length);
        int height = Math.max(dp(40), getHeight() - pad);
        ViewGroup.LayoutParams lp = indicator.getLayoutParams();
        if (lp.width != width || lp.height != height) {
            lp.width = width;
            lp.height = height;
            indicator.setLayoutParams(lp);
        }
        float next = selectedIndex * ((getWidth() - pad) / (float) MODES.length);
        if (animate && next == targetX) return;
        targetX = next;
        indicator.animate().cancel();
        if (!animate || !ValueAnimator.areAnimatorsEnabled() || new RelaySettings(getContext()).reducedMotion()) {
            indicator.setTranslationX(next);
            return;
        }
        indicator.animate()
                .translationX(next)
                .setDuration(180)
                .setInterpolator(new PathInterpolator(.22f, 1f, .36f, 1f))
                .start();
    }

    private void styleButton(Button b, TransportMode mode, boolean active) {
        String raw = mode.chipLabel;
        int newline = raw.indexOf('\n');
        SpannableString span = new SpannableString(raw);
        int primaryColor = active ? Color.WHITE : GlassUI.INK;
        int secondaryColor = active ? 0xd8ffffff : 0xff686868;
        if (newline > 0) {
            span.setSpan(new AbsoluteSizeSpan(11, true), 0, newline, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            span.setSpan(new StyleSpan(Typeface.BOLD), 0, newline, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            span.setSpan(new ForegroundColorSpan(primaryColor), 0, newline, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            span.setSpan(new AbsoluteSizeSpan(9, true), newline + 1, raw.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            span.setSpan(new ForegroundColorSpan(secondaryColor), newline + 1, raw.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else {
            span.setSpan(new AbsoluteSizeSpan(11, true), 0, raw.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            span.setSpan(new ForegroundColorSpan(primaryColor), 0, raw.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        b.setText(span);
        b.setContentDescription(mode.label + (active ? ", selected" : ""));
    }
}
