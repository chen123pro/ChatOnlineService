package org.chatonline.client;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

final class ChatUi {
    static final int PAPER = 0xfff5f7f2;
    static final int WHITE = 0xffffffff;
    static final int SURFACE = 0xfffbfcfa;
    static final int SURFACE_ALT = 0xffeef3ee;
    static final int INK = 0xff172b23;
    static final int MUTED = 0xff506458;
    static final int LINE = 0xffd9e3d9;
    static final int FOREST = 0xff173f33;
    static final int ACCENT = 0xff2f725c;
    static final int LIME = 0xffdaf5a9;
    static final int MINT = 0xffe5f1dd;
    static final int HINT = 0xffd4e8d7;
    static final int ERROR = 0xff922f36;
    static final int ERROR_BG = 0xfffbecee;

    private final Context context;

    ChatUi(Context context) { this.context = context; }

    int dp(float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    LinearLayout column() {
        LinearLayout view = new LinearLayout(context);
        view.setOrientation(LinearLayout.VERTICAL);
        view.setClipToPadding(false);
        return view;
    }

    LinearLayout row() {
        LinearLayout view = new LinearLayout(context);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    void pad(View view, int left, int top, int right, int bottom) {
        view.setPadding(dp(left), dp(top), dp(right), dp(bottom));
    }

    void add(LinearLayout column, View child, int top) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = dp(top);
        column.addView(child, layout);
    }

    TextView text(String value, int size, int color, boolean strong) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        view.setLineSpacing(dp(2), 1f);
        if (strong) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    GradientDrawable rounded(int fill, int radius, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        if (stroke != 0) shape.setStroke(dp(1), stroke);
        return shape;
    }

    RippleDrawable ripple(int fill, int radius, int stroke) {
        return new RippleDrawable(ColorStateList.valueOf(0x24173f33),
                rounded(fill, radius, stroke), rounded(WHITE, radius, 0));
    }

    Button button(String label, boolean primary, View.OnClickListener action) {
        Button button = new Button(context);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setTextColor(primary ? WHITE : FOREST);
        button.setStateListAnimator(null);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setMinWidth(dp(48));
        button.setMinimumWidth(dp(48));
        button.setBackground(ripple(primary ? FOREST : MINT, 14, 0));
        button.setElevation(dp(1));
        pad(button, 16, 8, 16, 8);
        button.setOnClickListener(action);
        return button;
    }

    void enabled(Button button, boolean enabled) {
        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1f : .58f);
    }

    EditText input(String hint, int type) {
        EditText field = new EditText(context);
        field.setSaveEnabled(false);
        field.setTextSize(16);
        field.setTextColor(INK);
        field.setHintTextColor(MUTED);
        field.setSingleLine(true);
        field.setInputType(type);
        field.setHint(hint);
        field.setMinimumHeight(dp(52));
        field.setBackground(rounded(SURFACE, 14, LINE));
        field.setOnFocusChangeListener((view, focused) ->
                field.setBackground(rounded(focused ? WHITE : SURFACE, 14, focused ? ACCENT : LINE)));
        pad(field, 14, 9, 14, 9);
        return field;
    }

    TextView avatar(String user, int size) {
        int[] fills = { MINT, 0xffe3edf9, 0xfff7e9d5, 0xffeee7f8 };
        String initial = user.substring(0, user.offsetByCodePoints(0, 1));
        TextView avatar = text(initial.toUpperCase(java.util.Locale.ROOT), size >= 44 ? 19 : 16,
                FOREST, true);
        avatar.setGravity(Gravity.CENTER);
        avatar.setBackground(rounded(fills[Math.floorMod(user.hashCode(), fills.length)], size / 3, 0));
        avatar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        avatar.setLayoutParams(new LinearLayout.LayoutParams(dp(size), dp(size)));
        return avatar;
    }

    View mark() {
        ImageView mark = new ImageView(context);
        mark.setImageResource(R.drawable.ic_chatonline);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return mark;
    }
}
