package org.chatonline.client;

import static org.chatonline.client.ChatUi.*;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

import org.json.JSONException;
import org.json.JSONObject;

public final class ChatActivity extends Activity {
    private static final int USER_INPUT = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
    private static final int MAX_THREADS = 80;
    private static final int MAX_MESSAGES = 80;
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{1,32}");
    private static final Pattern IPV4 = Pattern.compile("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}");

    private enum Screen { CONNECT, AUTH, INBOX, CHAT }
    private enum Request { REGISTER, LOGIN, SEND }

    private static final class Message {
        final String text;
        final boolean outgoing;
        final Date time = new Date();

        Message(String text, boolean outgoing) {
            this.text = text;
            this.outgoing = outgoing;
        }
    }

    private static final class Conversation {
        final String user;
        final ArrayDeque<Message> messages = new ArrayDeque<>();
        int unread;
        String draft = "";
        String error = "";

        Conversation(String user) { this.user = user; }
    }

    private final Map<String, Conversation> conversations = new LinkedHashMap<>();
    private ChatUi ui;
    private SharedPreferences settings;
    private LinearLayout page, inbox, messages;
    private ScrollView messageScroll;
    private EditText host, port, username, password, composer;
    private Button primary, secondary, send;
    private TextView notice, chatNotice;
    private Screen screen;
    private OnBackInvokedCallback backCallback;
    private AlertDialog activeDialog;
    private Conversation selected, pendingThread;
    private ChatConnection connection;
    private Request pending;
    private int generation;
    private String address, endpointPort, account = "", token = "", pendingText = "";
    private String entryMessage = "";
    private boolean entryError, signingUp;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        ui = new ChatUi(this);
        settings = getSharedPreferences("server", MODE_PRIVATE);
        address = settings.getString("address", "");
        endpointPort = settings.getString("port", "8888");

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(PAPER);
        page = ui.column();
        page.setFocusableInTouchMode(true);
        root.addView(page, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL));
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                return insets;
            });
        }
        setContentView(root);
        show(Screen.CONNECT);
    }

    private void show(Screen next) {
        screen = next;
        page.removeAllViews();
        page.requestFocus();
        host = port = username = password = composer = null;
        primary = secondary = send = null;
        notice = chatNotice = null;
        inbox = messages = null;
        messageScroll = null;
        switch (screen) {
            case CONNECT: buildEntry(false); break;
            case AUTH: buildEntry(true); break;
            case INBOX: buildInbox(); break;
            case CHAT: buildChat(); break;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (backCallback != null) getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            backCallback = screen == Screen.CONNECT ? null : this::goBack;
            if (backCallback != null) getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
    }

    private void buildEntry(boolean auth) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
        LinearLayout content = ui.column();
        ui.pad(content, 20, 18, 20, 28);
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));

        LinearLayout hero = ui.column();
        hero.setBackground(ui.rounded(FOREST, 26, 0));
        ui.pad(hero, 22, 22, 22, 24);
        hero.addView(ui.mark(), new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        ui.add(hero, ui.text("ChatOnline", 35, WHITE, true), 15);
        String description = auth ? "TLS 已连接 · " + address + ":" + endpointPort : "通过 TLS 连接你的聊天服务器";
        ui.add(hero, ui.text(description, 14, HINT, false), 5);
        ui.add(content, hero, 0);

        LinearLayout card = ui.column();
        card.setBackground(ui.rounded(WHITE, 24, LINE));
        ui.pad(card, 18, 18, 18, 18);
        String heading = auth ? (signingUp ? "注册账户" : "登录账户") : "连接服务器";
        TextView title = ui.text(heading, 24, INK, true);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        ui.add(card, title, 0);
        if (auth) {
            username = ui.input("字母、数字或下划线", USER_INPUT);
            username.setText(account);
            field(card, "用户名", username, 16);
            password = ui.input("12–128 个 UTF-8 字节", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            if (Build.VERSION.SDK_INT >= 26) password.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            field(card, "密码", password, 12);
            primary = ui.button(signingUp ? "注册" : "登录", true, v -> authenticate());
            secondary = ui.button(signingUp ? "返回登录" : "创建账户", false, v -> switchAuth());
            nextField(username, password);
            submitOnDone(password, this::authenticate);
        } else {
            host = ui.input("例如 203.0.113.10", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            host.setText(address);
            field(card, "服务器 IPv4 地址", host, 16);
            port = ui.input("8888", InputType.TYPE_CLASS_NUMBER);
            port.setText(endpointPort);
            field(card, "对外端口", port, 12);
            primary = ui.button("连接", true, v -> startConnection());
            secondary = ui.button("取消连接", false, v -> connection.close());
            nextField(host, port);
            submitOnDone(port, this::startConnection);
        }
        notice = feedback();
        ui.add(card, notice, 12);
        ui.add(card, primary, 16);
        ui.add(card, secondary, 8);
        ui.add(content, card, 14);
        if (auth) {
            ui.add(content, ui.button("更换服务器", false, v -> connection.close()), 12);
        }
        renderEntry();
    }

    private void field(LinearLayout card, String name, EditText input, int top) {
        input.setId(View.generateViewId());
        TextView label = ui.text(name, 14, INK, true);
        label.setLabelFor(input.getId());
        ui.add(card, label, top);
        ui.add(card, input, 5);
    }

    private static void nextField(EditText current, EditText next) {
        current.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        current.setNextFocusForwardId(next.getId());
    }

    private void submitOnDone(EditText field, Runnable action) {
        field.setImeOptions(EditorInfo.IME_ACTION_DONE);
        field.setOnEditorActionListener((view, id, event) -> {
            if (id != EditorInfo.IME_ACTION_DONE) return false;
            action.run();
            return true;
        });
    }

    private TextView feedback() {
        TextView view = ui.text("", 14, FOREST, false);
        view.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.pad(view, 12, 8, 12, 8);
        return view;
    }

    private void feedback(TextView view, String text, boolean error) {
        view.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        view.setText(text);
        view.setTextColor(error ? ERROR : FOREST);
        view.setBackground(ui.rounded(error ? ERROR_BG : MINT, 12, 0));
    }

    private void renderEntry() {
        feedback(notice, entryMessage, entryError);
        if (screen == Screen.CONNECT) {
            boolean ready = connection == null;
            ui.enabled(primary, ready);
            host.setEnabled(ready);
            port.setEnabled(ready);
            secondary.setVisibility(ready ? View.GONE : View.VISIBLE);
        } else {
            boolean ready = pending == null;
            ui.enabled(primary, ready);
            ui.enabled(secondary, ready);
            username.setEnabled(ready);
            password.setEnabled(ready);
        }
    }

    private void entryStatus(String text, boolean error) {
        entryMessage = text;
        entryError = error;
        renderEntry();
    }

    private void buildInbox() {
        LinearLayout header = ui.column();
        header.setBackgroundColor(FOREST);
        ui.pad(header, 20, 14, 20, 20);
        LinearLayout bar = ui.row();
        bar.addView(ui.mark(), new LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)));
        TextView brand = ui.text("ChatOnline", 19, WHITE, true);
        LinearLayout.LayoutParams brandSize = new LinearLayout.LayoutParams(0, -2, 1);
        brandSize.leftMargin = ui.dp(10);
        bar.addView(brand, brandSize);
        bar.addView(ui.button("账户", false, v -> showAccount()));
        ui.add(header, bar, 0);
        TextView title = ui.text("会话", 35, WHITE, true);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        ui.add(header, title, 15);
        ui.add(header, ui.text("已登录 · " + account, 14, HINT, false), 2);
        ui.add(page, header, 0);

        LinearLayout tools = ui.row();
        ui.pad(tools, 20, 12, 20, 10);
        TextView section = ui.text("在线私聊", 16, MUTED, true);
        tools.addView(section, new LinearLayout.LayoutParams(0, -2, 1));
        tools.addView(ui.button("＋ 新建私聊", true, v -> newConversation()));
        ui.add(page, tools, 0);

        ScrollView scroll = new ScrollView(this);
        inbox = ui.column();
        ui.pad(inbox, 20, 0, 20, 18);
        scroll.addView(inbox, new ScrollView.LayoutParams(-1, -2));
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        refreshInbox();
    }

    private void refreshInbox() {
        inbox.removeAllViews();
        if (conversations.isEmpty()) {
            LinearLayout empty = ui.column();
            ui.pad(empty, 18, 18, 18, 18);
            empty.setBackground(ui.rounded(WHITE, 18, LINE));
            ui.add(empty, ui.text("还没有会话", 19, INK, true), 0);
            ui.add(empty, ui.text("输入对方用户名，开始第一条私聊。", 14, MUTED, false), 4);
            ui.add(inbox, empty, 2);
            return;
        }
        ArrayList<Conversation> ordered = new ArrayList<>(conversations.values());
        Collections.reverse(ordered);
        ordered.sort(Comparator.comparingInt((Conversation item) -> item.unread == 0 ? 1 : 0));
        for (Conversation thread : ordered) ui.add(inbox, conversationRow(thread), 8);
    }

    private View conversationRow(Conversation thread) {
        LinearLayout row = ui.row();
        row.setBackground(ui.ripple(WHITE, 18, LINE));
        ui.pad(row, 12, 10, 12, 10);
        row.addView(ui.avatar(thread.user, 46));
        LinearLayout info = ui.column();
        ui.pad(info, 12, 0, 10, 0);
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        ui.add(info, preview(thread.user, 17, INK, true), 0);
        Message last = thread.messages.peekLast();
        String summary = last == null ? "暂无消息" : (last.outgoing ? "你：" : "") + last.text;
        ui.add(info, preview(summary, 14, MUTED, false), 2);
        LinearLayout end = ui.column();
        end.setGravity(Gravity.END);
        if (last != null) end.addView(ui.text(time(last), 12, MUTED, false));
        if (thread.unread > 0) {
            String count = thread.unread > 99 ? "99+" : String.valueOf(thread.unread);
            TextView badge = ui.text(count, 12, FOREST, true);
            badge.setContentDescription(count + " 条未读消息");
            badge.setBackground(ui.rounded(LIME, 12, 0));
            ui.pad(badge, 8, 1, 8, 1);
            end.addView(badge);
        }
        row.addView(end);
        row.setFocusable(true);
        row.setOnClickListener(v -> openChat(thread));
        return row;
    }

    private TextView preview(String value, int size, int color, boolean strong) {
        TextView text = ui.text(value, size, color, strong);
        text.setMaxLines(1);
        text.setEllipsize(TextUtils.TruncateAt.END);
        return text;
    }

    private void showAccount() {
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("当前账户")
                .setMessage(account + "\n" + address + ":" + endpointPort)
                .setNegativeButton("返回", null)
                .setPositiveButton("退出登录", (window, which) -> {
                    if (connection != null) connection.close();
                }).create();
        showDialog(dialog);
    }

    private void newConversation() {
        LinearLayout form = ui.column();
        ui.pad(form, 22, 8, 22, 0);
        EditText recipient = ui.input("字母、数字或下划线", USER_INPUT);
        field(form, "对方用户名", recipient, 8);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("新建私聊").setView(form)
                .setNegativeButton("取消", null).setPositiveButton("打开会话", null).create();
        showDialog(dialog);
        Runnable open = () -> {
            String user = value(recipient).trim();
            if (!USERNAME.matcher(user).matches()) {
                recipient.setError("请输入 1–32 个字母、数字或下划线");
                return;
            }
            dialog.dismiss();
            if (screen == Screen.INBOX) openChat(thread(user));
        };
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> open.run());
        submitOnDone(recipient, open);
    }

    private void showDialog(AlertDialog dialog) {
        activeDialog = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (activeDialog == dialog) activeDialog = null;
        });
        dialog.show();
    }

    private Conversation thread(String user) {
        Conversation existing = conversations.get(user);
        if (existing != null) return existing;
        if (conversations.size() >= MAX_THREADS) {
            String oldest = null;
            for (Conversation candidate : conversations.values()) {
                if (candidate == selected || candidate == pendingThread) continue;
                if (oldest == null) oldest = candidate.user;
                if (candidate.unread == 0 && candidate.draft.isEmpty()) {
                    oldest = candidate.user;
                    break;
                }
            }
            conversations.remove(oldest);
        }
        Conversation created = new Conversation(user);
        conversations.put(user, created);
        return created;
    }

    private void openChat(Conversation thread) {
        selected = thread;
        thread.unread = 0;
        show(Screen.CHAT);
    }

    private void buildChat() {
        LinearLayout header = ui.row();
        header.setBackgroundColor(WHITE);
        ui.pad(header, 12, 8, 16, 8);
        Button back = ui.button("‹", false, v -> returnToInbox());
        back.setTextSize(27);
        back.setContentDescription("返回会话列表");
        header.addView(back);
        TextView avatar = ui.avatar(selected.user, 40);
        LinearLayout.LayoutParams avatarSize = (LinearLayout.LayoutParams) avatar.getLayoutParams();
        avatarSize.leftMargin = ui.dp(10);
        header.addView(avatar);
        LinearLayout identity = ui.column();
        ui.pad(identity, 10, 0, 0, 0);
        header.addView(identity, new LinearLayout.LayoutParams(0, -2, 1));
        TextView title = preview(selected.user, 19, INK, true);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        ui.add(identity, title, 0);
        ui.add(identity, ui.text("在线私聊", 12, MUTED, false), 0);
        ui.add(page, header, 0);
        divider();

        messageScroll = new ScrollView(this);
        messages = ui.column();
        ui.pad(messages, 16, 14, 16, 16);
        messageScroll.addView(messages, new ScrollView.LayoutParams(-1, -2));
        LinearLayout history = messages;
        messageScroll.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int oldHeight = oldBottom - oldTop;
            if (oldHeight > bottom - top && history.getHeight() - oldHeight - view.getScrollY() < ui.dp(56)) {
                view.scrollTo(0, history.getHeight());
            }
        });
        page.addView(messageScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        divider();

        LinearLayout footer = ui.column();
        footer.setBackgroundColor(WHITE);
        ui.pad(footer, 12, 8, 12, 10);
        chatNotice = feedback();
        ui.add(footer, chatNotice, 0);
        LinearLayout actions = ui.row();
        actions.setGravity(Gravity.BOTTOM);
        composer = ui.input("输入消息", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        composer.setSingleLine(false);
        composer.setMaxLines(4);
        composer.setText(selected.draft);
        composer.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        actions.addView(composer, new LinearLayout.LayoutParams(0, -2, 1));
        send = ui.button("发送", true, v -> sendMessage());
        LinearLayout.LayoutParams sendSize = new LinearLayout.LayoutParams(-2, -2);
        sendSize.leftMargin = ui.dp(8);
        actions.addView(send, sendSize);
        ui.add(footer, actions, 4);
        ui.add(page, footer, 0);
        renderComposer();
        refreshMessages(true);
    }

    private void divider() {
        View divider = new View(this);
        divider.setBackgroundColor(LINE);
        page.addView(divider, new LinearLayout.LayoutParams(-1, ui.dp(1)));
    }

    private void renderComposer() {
        boolean sendingHere = pendingThread == selected;
        composer.setEnabled(!sendingHere);
        ui.enabled(send, pending == null);
        String message = sendingHere ? "发送中…" : selected.error;
        feedback(chatNotice, message, !sendingHere && !message.isEmpty());
    }

    private void refreshMessages(boolean scrollToBottom) {
        messages.removeAllViews();
        if (selected.messages.isEmpty()) {
            TextView empty = ui.text("此会话暂无消息", 14, MUTED, false);
            empty.setGravity(Gravity.CENTER);
            ui.add(messages, empty, 16);
        }
        for (Message message : selected.messages) {
            LinearLayout line = ui.row();
            line.setGravity(message.outgoing ? Gravity.END : Gravity.START);
            LinearLayout bubble = ui.column();
            bubble.setBackground(ui.rounded(message.outgoing ? MINT : WHITE, 17, message.outgoing ? 0 : LINE));
            ui.pad(bubble, 13, 8, 13, 8);
            TextView content = ui.text(message.text, 16, INK, false);
            int available = getResources().getConfiguration().screenWidthDp;
            content.setMaxWidth(ui.dp(Math.max(120, Math.min(400, available - 110))));
            content.setTextIsSelectable(true);
            ui.add(bubble, content, 0);
            String meta = message.outgoing ? "已排队 · " + time(message) : time(message);
            TextView timestamp = ui.text(meta, 11, MUTED, false);
            timestamp.setGravity(message.outgoing ? Gravity.END : Gravity.START);
            ui.add(bubble, timestamp, 2);
            line.addView(bubble, new LinearLayout.LayoutParams(-2, -2));
            ui.add(messages, line, 8);
        }
        if (scrollToBottom) {
            ScrollView scroll = messageScroll;
            LinearLayout history = messages;
            scroll.post(() -> scroll.scrollTo(0, history.getHeight()));
        }
    }

    private String time(Message message) {
        return android.text.format.DateFormat.getTimeFormat(this).format(message.time);
    }

    private void addMessage(Conversation thread, String text, boolean outgoing) {
        if (thread.messages.size() >= MAX_MESSAGES) thread.messages.removeFirst();
        thread.messages.addLast(new Message(text, outgoing));
        conversations.remove(thread.user);
        conversations.put(thread.user, thread);
        if (screen == Screen.INBOX) refreshInbox();
        if (screen == Screen.CHAT && selected == thread) {
            int distance = messages.getHeight() - messageScroll.getHeight() - messageScroll.getScrollY();
            refreshMessages(outgoing || distance < ui.dp(56));
        }
    }

    private void switchAuth() {
        account = value(username).trim();
        signingUp = !signingUp;
        entryMessage = "";
        hideKeyboard();
        show(Screen.AUTH);
    }

    private void startConnection() {
        if (connection != null) return;
        address = value(host).trim();
        endpointPort = value(port).trim();
        int number;
        try { number = Integer.parseInt(endpointPort); }
        catch (NumberFormatException e) { number = 0; }
        if (!validAddress(address) || number < 1 || number > 65535) {
            entryStatus("请输入有效的 IPv4 地址和 1–65535 之间的端口", true);
            return;
        }
        hideKeyboard();
        int current = ++generation;
        connection = new ChatConnection(new ChatConnection.Listener() {
            private void update(Runnable action) {
                runOnUiThread(() -> { if (current == generation) action.run(); });
            }

            @Override public void connected() {
                update(() -> {
                    settings.edit().putString("address", address).putString("port", endpointPort).apply();
                    entryMessage = "";
                    signingUp = false;
                    show(Screen.AUTH);
                });
            }

            @Override public void frame(JSONObject frame) { update(() -> receive(frame)); }

            @Override public void disconnected(String reason) { update(() -> finishSession(reason)); }
        });
        connection.connect(address, number);
        entryStatus("正在建立 TLS 连接…", false);
    }

    private static boolean validAddress(String ip) {
        if (!IPV4.matcher(ip).matches()) return false;
        for (String part : ip.split("\\.")) {
            if (Integer.parseInt(part) > 255) return false;
        }
        return true;
    }

    private void authenticate() {
        if (connection == null || pending != null || screen != Screen.AUTH) return;
        account = value(username).trim();
        String secret = value(password);
        int bytes = byteLength(secret);
        if (!USERNAME.matcher(account).matches()) {
            entryStatus("用户名限 1–32 个字母、数字或下划线", true);
            return;
        }
        if (bytes < 12 || bytes > 128) {
            entryStatus("密码长度须为 12–128 个 UTF-8 字节", true);
            return;
        }
        hideKeyboard();
        try {
            connection.send(json("op", signingUp ? "register" : "login", "user", account, "password", secret));
            pending = signingUp ? Request.REGISTER : Request.LOGIN;
            entryStatus(signingUp ? "正在注册…" : "正在登录…", false);
        } catch (IllegalArgumentException | IllegalStateException e) {
            entryStatus(e.getMessage(), true);
        }
    }

    private void sendMessage() {
        if (connection == null || pending != null) return;
        String text = value(composer);
        if (text.isEmpty() || byteLength(text) > 4096) {
            selected.error = "消息正文须为 1–4096 个 UTF-8 字节";
            renderComposer();
            return;
        }
        try {
            connection.send(json("op", "send", "token", token, "to", selected.user, "text", text));
            selected.draft = text;
            selected.error = "";
            pendingThread = selected;
            pendingText = text;
            pending = Request.SEND;
        } catch (IllegalArgumentException | IllegalStateException e) {
            selected.error = e.getMessage();
        }
        renderComposer();
    }

    private void receive(JSONObject frame) {
        if (frame.has("event")) {
            String from = frame.optString("from");
            if (!token.isEmpty() && "message".equals(frame.optString("event")) && USERNAME.matcher(from).matches()) {
                Conversation thread = thread(from);
                if (selected != thread) thread.unread = Math.min(100, thread.unread + 1);
                addMessage(thread, frame.optString("text"), false);
            }
            return;
        }

        Request request = pending;
        pending = null;
        if (request == null) return;
        String status = frame.optString("status");
        switch (request) {
            case REGISTER:
                if ("ok".equals(status)) {
                    signingUp = false;
                    entryMessage = "注册成功，请登录";
                    entryError = false;
                    show(Screen.AUTH);
                } else entryStatus(statusText(status), true);
                break;
            case LOGIN:
                String sessionToken = frame.optString("token");
                if ("ok".equals(status) && !sessionToken.isEmpty()) {
                    token = sessionToken;
                    password.setText("");
                    show(Screen.INBOX);
                } else entryStatus(statusText(status), true);
                break;
            case SEND:
                completeSend(status);
                break;
        }
    }

    private void completeSend(String status) {
        Conversation thread = pendingThread;
        String text = pendingText;
        pendingThread = null;
        pendingText = "";
        if ("queued".equals(status)) {
            thread.draft = "";
            if (screen == Screen.CHAT && selected == thread) composer.setText("");
            addMessage(thread, text, true);
        } else {
            thread.error = statusText(status);
        }
        if (screen == Screen.CHAT) renderComposer();
    }

    private static String statusText(String status) {
        switch (status) {
            case "name_taken": return "该用户名已注册";
            case "invalid_credentials": return "用户名或密码不正确";
            case "already_online": return "该账户已在另一条连接登录";
            case "already_authenticated": return "当前连接已登录";
            case "unauthorized": return "会话无效，请断开后重新登录";
            case "offline": return "对方不在线，消息未发送";
            case "recipient_unavailable": return "对方暂时无法接收，消息未发送";
            case "busy": return "服务器繁忙，请稍后重试";
            case "unavailable": return "账户服务暂不可用，请稍后重试";
            case "invalid_request": return "服务器拒绝了请求，请检查输入";
            default: return "请求未完成，请稍后重试";
        }
    }

    private void finishSession(String reason) {
        ++generation;
        if (activeDialog != null) activeDialog.dismiss();
        hideKeyboard();
        connection = null;
        pending = null;
        pendingThread = null;
        pendingText = "";
        token = "";
        account = "";
        if (password != null) password.setText("");
        selected = null;
        conversations.clear();
        entryMessage = reason;
        entryError = !"已断开".equals(reason);
        show(Screen.CONNECT);
    }

    private void returnToInbox() {
        selected.draft = value(composer);
        selected = null;
        hideKeyboard();
        show(Screen.INBOX);
    }

    private void goBack() {
        switch (screen) {
            case CHAT: returnToInbox(); break;
            case INBOX: showAccount(); break;
            case AUTH: connection.close(); break;
            case CONNECT: super.onBackPressed(); break;
        }
    }

    private void hideKeyboard() {
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(page.getWindowToken(), 0);
        page.requestFocus();
    }

    private static String value(EditText input) { return input.getText().toString(); }

    private static int byteLength(String value) { return value.getBytes(StandardCharsets.UTF_8).length; }

    private static JSONObject json(String... pairs) {
        JSONObject request = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) request.put(pairs[i], pairs[i + 1]);
        } catch (JSONException e) {
            throw new IllegalArgumentException("请求格式错误", e);
        }
        return request;
    }

    @SuppressLint("GestureBackNavigation") // Android 13+ uses the OnBackInvokedCallback registered in show().
    @Override public void onBackPressed() {
        if (Build.VERSION.SDK_INT < 33) goBack();
        else super.onBackPressed();
    }

    @Override protected void onDestroy() {
        ++generation;
        if (activeDialog != null) activeDialog.dismiss();
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        }
        if (connection != null) connection.close();
        super.onDestroy();
    }
}
