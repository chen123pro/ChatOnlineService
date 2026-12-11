package org.chatonline.client;

import static org.chatonline.client.ChatUi.*;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.method.PasswordTransformationMethod;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.ProviderException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ChatActivity extends Activity {
    private static final int USER_INPUT = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
    private static final int MAX_THREADS = 80;
    private static final int MAX_MESSAGES = 80;
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{1,32}");
    // Keep the mobile client pointed at the deployment described by the server config.
    // Public endpoint used by phones outside the server's private network.
    private static final String SERVER_ADDRESS = "139.199.83.216";
    private static final int SERVER_PORT = 8888;
    private static final ExecutorService CREDENTIAL_IO = Executors.newSingleThreadExecutor();

    private enum Screen { CONNECT, AUTH, INBOX, CONTACTS, DISCOVER, ME, CHAT, GROUP_CHAT }
    private enum Request { REGISTER, LOGIN, SEND, PING, CHANGE_PASSWORD,
        FRIEND_ADD, FRIEND_REQUEST, FRIEND_REQUESTS, FRIEND_ACCEPT, FRIEND_REJECT,
        FRIEND_REMOVE, FRIENDS, GROUP_CREATE, GROUP_ADD, GROUP_REMOVE, GROUPS, GROUP_SEND,
        HISTORY_CHAT, HISTORY_GROUP, FRIEND_STATUS }

    private static final class Message {
        long id;
        final String text;
        final boolean outgoing;
        boolean read;
        final Date time = new Date();

        Message(String text, boolean outgoing) {
            this.text = text;
            this.outgoing = outgoing;
            this.read = !outgoing;
        }

        Message(String text, boolean outgoing, long seconds) {
            this.text = text;
            this.outgoing = outgoing;
            this.read = !outgoing;
            this.time.setTime(seconds * 1000L);
        }

        Message(String text, boolean outgoing, long seconds, long id) {
            this(text, outgoing, seconds);
            this.id = id;
        }
    }

    private static final class Conversation {
        final String user;
        final ArrayDeque<Message> messages = new ArrayDeque<>();
        int unread;
        String draft = "";
        String error = "";
        boolean historyLoaded;

        Conversation(String user) { this.user = user; }
    }

    private static final class GroupConversation {
        final long id;
        final String name;
        final ArrayDeque<Message> messages = new ArrayDeque<>();
        int unread;
        String draft = "";
        String error = "";
        boolean historyLoaded;

        GroupConversation(long id, String name) { this.id = id; this.name = name; }
    }

    private final Map<String, Conversation> conversations = new LinkedHashMap<>();
    private final Map<Long, GroupConversation> groupConversations = new LinkedHashMap<>();
    private final Map<String, Boolean> onlineFriends = new LinkedHashMap<>();
    private ChatUi ui;
    private RememberedLogin rememberedLogin;
    private RememberedLogin.Entry remembered;
    private LinearLayout page, inbox, messages;
    private ScrollView messageScroll;
    private EditText username, password, composer, conversationSearch;
    private CheckBox rememberPassword;
    private Button primary, secondary, send;
    private TextView notice, chatNotice, inboxSummary, friendRequestSummary;
    private Screen screen;
    private OnBackInvokedCallback backCallback;
    private AlertDialog activeDialog;
    private PasswordChange passwordChange;
    private Conversation selected, pendingThread;
    private GroupConversation selectedGroup, pendingGroup;
    private ChatConnection connection;
    private Request pending;
    private Request pendingGroupAction;
    private boolean contactsLoaded;
    private int pendingFriendRequests;
    private Handler heartbeatHandler;
    private final Runnable heartbeat = this::sendHeartbeat;
    private final Runnable clearTyping = () -> {
        if (chatNotice != null) feedback(chatNotice, "", false);
    };
    private long lastTypingSent;
    private int generation;
    private String address, endpointPort, account = "", token = "", pendingText = "";
    private String entryMessage = "";
    private boolean entryError, signingUp, rememberAccount;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        ui = new ChatUi(this);
        rememberedLogin = new RememberedLogin(this);
        heartbeatHandler = new Handler(Looper.getMainLooper());
        address = SERVER_ADDRESS;
        endpointPort = Integer.toString(SERVER_PORT);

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
        startConnection();
    }

    private void show(Screen next) {
        screen = next;
        page.removeAllViews();
        page.requestFocus();
        username = password = composer = null;
        rememberPassword = null;
        primary = secondary = send = null;
        notice = chatNotice = friendRequestSummary = null;
        inbox = messages = null;
        messageScroll = null;
        switch (screen) {
            case CONNECT: buildEntry(false); break;
            case AUTH: buildEntry(true); break;
            case INBOX: buildInbox(); break;
            case CONTACTS: buildContacts(); break;
            case DISCOVER: buildDiscover(); break;
            case ME: buildMe(); break;
            case CHAT: buildChat(); break;
            case GROUP_CHAT: buildGroupChat(); break;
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
        hero.setElevation(ui.dp(2));
        if (auth) {
            ui.pad(hero, 18, 16, 18, 16);
            LinearLayout brand = ui.row();
            brand.addView(ui.mark(), new LinearLayout.LayoutParams(ui.dp(36), ui.dp(36)));
            LinearLayout.LayoutParams nameSize = new LinearLayout.LayoutParams(0, -2, 1);
            nameSize.leftMargin = ui.dp(10);
            brand.addView(ui.text("ChatOnline", 24, WHITE, true), nameSize);
            ui.add(hero, brand, 0);
            ui.add(hero, ui.text("TLS 已连接 · " + endpoint(), 14, HINT, false), 6);
        } else {
            ui.pad(hero, 22, 22, 22, 24);
            hero.addView(ui.mark(), new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
            ui.add(hero, ui.text("ChatOnline", 35, WHITE, true), 15);
            ui.add(hero, ui.text("通过 TLS 连接你的聊天服务器", 14, HINT, false), 5);
        }
        ui.add(content, hero, 0);

        LinearLayout card = ui.column();
        card.setBackground(ui.rounded(WHITE, 24, LINE));
        card.setElevation(ui.dp(2));
        ui.pad(card, 18, 18, 18, 18);
        String heading = auth ? (signingUp ? "注册账户" : "登录账户") : "连接服务器";
        TextView title = ui.text(heading, 24, INK, true);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        ui.add(card, title, 0);
        if (auth) {
            username = ui.input("字母、数字或下划线", USER_INPUT);
            username.setText(account);
            field(card, "用户名", username, 16);
            password = passwordField(card, "密码", 12);
            if (!signingUp) buildRememberOption(card);
            primary = ui.button(signingUp ? "注册" : "登录", true, v -> authenticate());
            secondary = ui.button(signingUp ? "返回登录" : "创建账户", false, v -> switchAuth());
            nextField(username, password);
            submitOnDone(password, this::authenticate);
        } else {
            ui.add(card, ui.text("服务端地址已固定", 14, HINT, false), 16);
            ui.add(card, ui.text(endpoint(), 18, INK, true), 6);
            primary = ui.button("连接", true, v -> startConnection());
            secondary = ui.button("取消连接", false, v -> connection.close());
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
        field(card, name, input, input, top);
    }

    private void field(LinearLayout card, String name, EditText input, View control, int top) {
        input.setId(View.generateViewId());
        TextView label = ui.text(name, 14, INK, true);
        label.setLabelFor(input.getId());
        ui.add(card, label, top);
        ui.add(card, control, 5);
    }

    private EditText passwordField(LinearLayout card, String name, int top) {
        EditText input = ui.input("12–128 个 UTF-8 字节", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        if (Build.VERSION.SDK_INT >= 26) input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        LinearLayout row = ui.row();
        row.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
        Button toggle = ui.button("显示", false, null);
        toggle.setContentDescription("显示" + name);
        toggle.setOnClickListener(v -> {
            boolean reveal = input.getTransformationMethod() != null;
            int start = input.getSelectionStart();
            int end = input.getSelectionEnd();
            input.setTransformationMethod(reveal ? null : PasswordTransformationMethod.getInstance());
            if (start >= 0 && end >= 0) input.setSelection(start, end);
            String action = reveal ? "隐藏" : "显示";
            toggle.setText(action);
            toggle.setContentDescription(action + name);
        });
        LinearLayout.LayoutParams buttonSize = new LinearLayout.LayoutParams(-2, -2);
        buttonSize.leftMargin = ui.dp(8);
        row.addView(toggle, buttonSize);
        field(card, name, input, row, top);
        return input;
    }

    private void buildRememberOption(LinearLayout card) {
        boolean prefill = remembered != null && remembered.username.equals(account);
        if (prefill) password.setText(remembered.password);
        EditText input = password;
        username.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            public void onTextChanged(CharSequence text, int start, int before, int count) { }
            public void afterTextChanged(Editable text) {
                if (remembered != null && !remembered.username.contentEquals(text)
                        && remembered.password.equals(value(input))) input.setText("");
            }
        });
        rememberPassword = new CheckBox(this);
        rememberPassword.setText("记住密码（仅此设备）");
        rememberPassword.setTextColor(INK);
        rememberPassword.setButtonTintList(ColorStateList.valueOf(FOREST));
        rememberPassword.setMinHeight(ui.dp(48));
        rememberPassword.setSaveEnabled(false);
        rememberPassword.setChecked(prefill);
        rememberPassword.setOnCheckedChangeListener((button, checked) -> {
            if (checked || remembered == null) return;
            remembered = null;
            String endpoint = endpoint();
            int current = generation;
            CREDENTIAL_IO.execute(() -> {
                if (!rememberedLogin.forget(endpoint)) credentialNotice(current, "无法清除已记住的密码");
            });
        });
        ui.add(card, rememberPassword, 4);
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
            secondary.setVisibility(ready ? View.GONE : View.VISIBLE);
        } else {
            boolean ready = pending == null;
            ui.enabled(primary, ready);
            ui.enabled(secondary, ready);
            username.setEnabled(ready);
            password.setEnabled(ready);
            if (rememberPassword != null) rememberPassword.setEnabled(ready);
        }
    }

    private void entryStatus(String text, boolean error) {
        entryMessage = text;
        entryError = error;
        renderEntry();
    }

    private void buildInbox() {
        LinearLayout header = ui.column();
        header.setBackgroundColor(PAPER);
        header.setElevation(ui.dp(2));
        ui.pad(header, 20, 14, 20, 20);
        LinearLayout bar = ui.row();
        bar.addView(ui.mark(), new LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)));
        TextView brand = ui.text("ChatOnline", 19, INK, true);
        LinearLayout.LayoutParams brandSize = new LinearLayout.LayoutParams(0, -2, 1);
        brandSize.leftMargin = ui.dp(10);
        bar.addView(brand, brandSize);
        bar.addView(ui.button("账户", false, v -> showAccount()));
        ui.add(header, bar, 0);
        TextView title = ui.text("会话", 32, INK, true);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        ui.add(header, title, 15);
        inboxSummary = ui.text(unreadSummary(), 13, MUTED, false);
        ui.add(header, inboxSummary, 5);
        ui.add(header, ui.text("已登录 · " + account, 14, MUTED, false), 2);
        ui.add(page, header, 0);

        LinearLayout tools = ui.row();
        ui.pad(tools, 20, 14, 20, 10);
        TextView section = ui.text("在线私聊", 16, MUTED, true);
        tools.addView(section, new LinearLayout.LayoutParams(0, -2, 1));
        tools.addView(ui.button("好友", false, v -> showFriendsMenu()));
        tools.addView(ui.button("群组", false, v -> showGroupsMenu()));
        tools.addView(ui.button("＋ 新建私聊", true, v -> newConversation()));
        ui.add(page, tools, 0);

        conversationSearch = ui.input("搜索会话或群组", USER_INPUT);
        LinearLayout.LayoutParams searchSize = new LinearLayout.LayoutParams(-1, -2);
        searchSize.setMargins(ui.dp(20), ui.dp(2), ui.dp(20), ui.dp(8));
        page.addView(conversationSearch, searchSize);
        conversationSearch.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            public void onTextChanged(CharSequence text, int start, int before, int count) { refreshInbox(); }
            public void afterTextChanged(Editable text) { }
        });

        ScrollView scroll = new ScrollView(this);
        inbox = ui.column();
        ui.pad(inbox, 20, 0, 20, 18);
        scroll.addView(inbox, new ScrollView.LayoutParams(-1, -2));
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        addBottomNav(Screen.INBOX);
        refreshInbox();
    }

    private TextView navItem(String label, Screen target, Screen active) {
        TextView item = ui.text(label, 12, target == active ? FOREST : MUTED, target == active);
        item.setGravity(Gravity.CENTER);
        item.setMinHeight(ui.dp(56));
        item.setBackground(ui.rounded(target == active ? MINT : WHITE, 14, 0));
        item.setOnClickListener(v -> { if (screen != target) show(target); });
        return item;
    }

    private void addBottomNav(Screen active) {
        LinearLayout nav = ui.row();
        nav.setGravity(Gravity.CENTER);
        nav.setBackgroundColor(WHITE);
        nav.setElevation(ui.dp(5));
        ui.pad(nav, 10, 6, 10, 8);
        for (Screen target : new Screen[]{Screen.INBOX, Screen.CONTACTS, Screen.DISCOVER, Screen.ME}) {
            String label = target == Screen.INBOX ? "微信\n会话" : target == Screen.CONTACTS ? "通讯录" :
                    target == Screen.DISCOVER ? "发现" : "我";
            nav.addView(navItem(label, target, active), new LinearLayout.LayoutParams(0, -2, 1));
        }
        page.addView(nav, new LinearLayout.LayoutParams(-1, -2));
    }

    private void buildContacts() {
        LinearLayout header = ui.column();
        header.setBackgroundColor(PAPER);
        ui.pad(header, 20, 18, 20, 14);
        ui.add(header, ui.text("通讯录", 30, INK, true), 0);
        ui.add(header, ui.text("好友与群聊都在这里", 14, MUTED, false), 5);
        page.addView(header, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout content = ui.column();
        ui.pad(content, 20, 12, 20, 18);
        ui.add(content, ui.button("新的朋友", false, v -> requestSocial(Request.FRIEND_REQUESTS,
                json("op", "friend_requests", "token", token))), 0);
        ui.add(content, ui.button("添加好友", true, v -> promptFriend("发送好友请求", Request.FRIEND_REQUEST)), 8);
        ui.add(content, ui.text("我的好友", 15, MUTED, true), 22);
        if (conversations.isEmpty()) {
            ui.add(content, ui.text("还没有好友会话", 15, INK, true), 8);
            ui.add(content, ui.text("添加好友后，可以在这里快速发起聊天", 14, MUTED, false), 4);
        } else {
            for (Conversation thread : conversations.values()) ui.add(content, contactRow(thread), 8);
        }
        ui.add(content, ui.text("群聊", 15, MUTED, true), 22);
        if (groupConversations.isEmpty()) ui.add(content, ui.text("还没有加入群聊", 14, MUTED, false), 8);
        else for (GroupConversation group : groupConversations.values()) ui.add(content, groupRow(group), 8);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        addBottomNav(Screen.CONTACTS);
        friendRequestSummary = ui.text("正在同步新的朋友请求…", 13, MUTED, false);
        ui.add(content, friendRequestSummary, 16);
        if (!contactsLoaded && pending == null)
            requestSocial(Request.FRIENDS, json("op", "friends", "token", token));
        else if (contactsLoaded && pending == null)
            requestSocial(Request.FRIEND_REQUESTS, json("op", "friend_requests", "token", token));
    }

    private View contactRow(Conversation thread) {
        LinearLayout row = ui.row();
        row.setBackground(ui.ripple(WHITE, 16, LINE));
        row.setElevation(ui.dp(1));
        ui.pad(row, 12, 12, 12, 12);
        row.addView(ui.avatar(thread.user, 44));
        LinearLayout info = ui.column();
        ui.pad(info, 12, 0, 0, 0);
        ui.add(info, ui.text(thread.user, 16, INK, true), 0);
        ui.add(info, ui.text("点击发起聊天", 13, MUTED, false), 4);
        boolean online = Boolean.TRUE.equals(onlineFriends.get(thread.user));
        ui.add(info, ui.text(online ? "在线" : "离线", 12, online ? ACCENT : MUTED, false), 3);
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        row.setOnClickListener(v -> openChat(thread));
        return row;
    }

    private void buildDiscover() {
        LinearLayout header = ui.column();
        header.setBackgroundColor(PAPER);
        ui.pad(header, 20, 18, 20, 14);
        ui.add(header, ui.text("发现", 30, INK, true), 0);
        ui.add(header, ui.text("探索聊天中的更多能力", 14, MUTED, false), 5);
        page.addView(header, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout content = ui.column();
        ui.pad(content, 20, 14, 20, 18);
        friendRequestSummary = ui.text("正在同步好友申请…", 13, MUTED, false);
        ui.add(content, friendRequestSummary, 0);
        addFeatureCard(content, "新的朋友", "处理好友申请", v -> requestSocial(Request.FRIEND_REQUESTS,
                json("op", "friend_requests", "token", token)));
        addFeatureCard(content, "群聊管理", "创建群聊或管理群成员", v -> showGroupsMenu());
        addFeatureCard(content, "消息搜索", "在当前会话列表中快速查找", v -> show(Screen.INBOX));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        addBottomNav(Screen.DISCOVER);
        requestSocial(Request.FRIEND_REQUESTS, json("op", "friend_requests", "token", token));
    }

    private void addFeatureCard(LinearLayout parent, String title, String subtitle, View.OnClickListener action) {
        LinearLayout card = ui.column();
        card.setBackground(ui.ripple(WHITE, 18, LINE));
        card.setElevation(ui.dp(1));
        ui.pad(card, 16, 14, 16, 14);
        ui.add(card, ui.text(title, 16, INK, true), 0);
        ui.add(card, ui.text(subtitle, 13, MUTED, false), 5);
        card.setOnClickListener(action);
        ui.add(parent, card, 10);
    }

    private void buildMe() {
        LinearLayout header = ui.column();
        header.setBackgroundColor(PAPER);
        ui.pad(header, 20, 18, 20, 14);
        ui.add(header, ui.text("我", 30, INK, true), 0);
        ui.add(header, ui.text("账号与应用设置", 14, MUTED, false), 5);
        page.addView(header, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout content = ui.column();
        ui.pad(content, 20, 14, 20, 18);
        LinearLayout profile = ui.row();
        profile.setBackground(ui.rounded(WHITE, 20, LINE));
        profile.setElevation(ui.dp(1));
        ui.pad(profile, 18, 16, 18, 16);
        profile.addView(ui.avatar(account, 56));
        LinearLayout identity = ui.column();
        ui.pad(identity, 14, 0, 0, 0);
        ui.add(identity, ui.text(account, 19, INK, true), 0);
        ui.add(identity, ui.text("ChatOnline 账号", 13, MUTED, false), 5);
        profile.addView(identity, new LinearLayout.LayoutParams(0, -2, 1));
        ui.add(content, profile, 0);
        ui.add(content, ui.button("账号与安全", false, v -> showAccount()), 14);
        ui.add(content, ui.button("退出登录", false, v -> showAccount()), 8);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        addBottomNav(Screen.ME);
    }

    private String unreadSummary() {
        int total = 0;
        for (Conversation thread : conversations.values()) total += thread.unread;
        for (GroupConversation group : groupConversations.values()) total += group.unread;
        return total == 0 ? "所有消息都已读" : total + " 条未读消息";
    }

    private void refreshInbox() {
        if (inboxSummary != null) inboxSummary.setText(unreadSummary());
        inbox.removeAllViews();
        if (conversations.isEmpty() && groupConversations.isEmpty()) {
            LinearLayout empty = ui.column();
            ui.pad(empty, 18, 18, 18, 18);
            empty.setBackground(ui.rounded(WHITE, 18, LINE));
            ui.add(empty, ui.text("还没有会话", 19, INK, true), 0);
            ui.add(empty, ui.text("输入用户名或打开群组，开始聊天。", 14, MUTED, false), 4);
            ui.add(inbox, empty, 2);
            return;
        }
        String query = conversationSearch == null ? "" : value(conversationSearch).trim().toLowerCase(java.util.Locale.ROOT);
        ArrayList<Conversation> ordered = new ArrayList<>(conversations.values());
        Collections.reverse(ordered);
        ordered.sort(Comparator.comparingInt((Conversation item) -> item.unread == 0 ? 1 : 0));
        int visible = 0;
        for (Conversation thread : ordered) {
            if (!query.isEmpty() && !thread.user.toLowerCase(java.util.Locale.ROOT).contains(query)) continue;
            ui.add(inbox, conversationRow(thread), 8);
            visible++;
        }
        for (GroupConversation group : groupConversations.values()) {
            if (!query.isEmpty() && !group.name.toLowerCase(java.util.Locale.ROOT).contains(query)) continue;
            ui.add(inbox, groupRow(group), 8);
            visible++;
        }
        if (visible == 0) {
            LinearLayout empty = ui.column();
            ui.pad(empty, 18, 20, 18, 20);
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setBackground(ui.rounded(WHITE, 18, LINE));
            ui.add(empty, ui.text(query.isEmpty() ? "暂无会话" : "没有找到匹配的会话", 18, INK, true), 0);
            ui.add(empty, ui.text(query.isEmpty() ? "开始一段私聊，或创建一个群组" : "请尝试搜索其他用户名或群组", 14, MUTED, false), 7);
            ui.add(inbox, empty, 10);
        }
    }

    private View conversationRow(Conversation thread) {
        LinearLayout row = ui.row();
        row.setBackground(ui.ripple(WHITE, 18, LINE));
        row.setElevation(ui.dp(1));
        row.setMinimumHeight(ui.dp(76));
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

    private View groupRow(GroupConversation group) {
        LinearLayout row = ui.row();
        row.setBackground(ui.ripple(WHITE, 18, LINE));
        row.setElevation(ui.dp(1));
        row.setMinimumHeight(ui.dp(76));
        ui.pad(row, 12, 10, 12, 10);
        row.addView(ui.avatar(group.name, 46));
        LinearLayout info = ui.column();
        ui.pad(info, 12, 0, 10, 0);
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        ui.add(info, preview(group.name, 17, INK, true), 0);
        Message last = group.messages.peekLast();
        ui.add(info, preview(last == null ? "暂无群消息" : last.text, 14, MUTED, false), 2);
        LinearLayout end = ui.column();
        end.setGravity(Gravity.END);
        if (last != null) end.addView(ui.text(time(last), 12, MUTED, false));
        if (group.unread > 0) {
            String count = group.unread > 99 ? "99+" : String.valueOf(group.unread);
            TextView badge = ui.text(count, 12, FOREST, true);
            badge.setContentDescription(count + " 条未读群消息");
            badge.setBackground(ui.rounded(LIME, 12, 0));
            ui.pad(badge, 8, 1, 8, 1);
            end.addView(badge);
        }
        row.addView(end);
        row.setFocusable(true);
        row.setOnClickListener(v -> openGroup(group.id, group.name));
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
                .setNeutralButton("修改密码", (window, which) -> new PasswordChange().show())
                .setNegativeButton("返回", null)
                .setPositiveButton("退出登录", (window, which) -> {
                    if (connection != null) connection.close();
                }).create();
        showDialog(dialog);
    }

    private final class PasswordChange {
        private final AlertDialog dialog;
        private final EditText current, replacement, confirm;
        private final TextView status;

        PasswordChange() {
            LinearLayout form = ui.column();
            ui.pad(form, 22, 0, 22, 8);
            current = passwordField(form, "当前密码", 12);
            replacement = passwordField(form, "新密码", 12);
            confirm = passwordField(form, "确认新密码", 12);
            nextField(current, replacement);
            nextField(replacement, confirm);
            submitOnDone(confirm, this::submit);
            status = feedback();
            status.setVisibility(View.GONE);
            ui.add(form, status, 8);
            ScrollView scroll = new ScrollView(ChatActivity.this);
            scroll.addView(form);
            dialog = new AlertDialog.Builder(ChatActivity.this).setTitle("修改密码").setView(scroll)
                    .setNegativeButton("取消", null).setPositiveButton("保存新密码", null).create();
        }

        void show() {
            if (connection == null || token.isEmpty()) return;
            passwordChange = this;
            showDialog(dialog);
            dialog.setCanceledOnTouchOutside(false);
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> submit());
        }

        private void submit() {
            if (connection == null) return;
            if (pending != null) {
                if (pending != Request.CHANGE_PASSWORD) feedback(status, "请等待当前请求完成", true);
                return;
            }
            String oldPassword = value(current);
            String newPassword = value(replacement);
            if (!validPassword(oldPassword) || !validPassword(newPassword)) {
                feedback(status, "当前密码和新密码须为 12–128 个 UTF-8 字节", true);
                return;
            }
            if (oldPassword.equals(newPassword)) {
                feedback(status, "新密码应与当前密码不同", true);
                return;
            }
            if (!newPassword.equals(value(confirm))) {
                feedback(status, "两次输入的新密码不一致", true);
                return;
            }
            try {
                connection.send(json("op", "change_password", "token", token,
                        "current_password", oldPassword, "new_password", newPassword));
                pending = Request.CHANGE_PASSWORD;
                setWaiting(true);
                getSystemService(InputMethodManager.class).hideSoftInputFromWindow(confirm.getWindowToken(), 0);
                feedback(status, "正在修改密码…", false);
            } catch (IllegalArgumentException | IllegalStateException e) {
                feedback(status, e.getMessage(), true);
            }
        }

        private void setWaiting(boolean waiting) {
            dialog.setCancelable(!waiting);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(!waiting);
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(!waiting);
            current.setEnabled(!waiting);
            replacement.setEnabled(!waiting);
            confirm.setEnabled(!waiting);
        }

        void complete(String result) {
            if ("ok".equals(result)) {
                if (rememberAccount) saveRemembered(value(replacement), true);
                dialog.dismiss();
                Toast.makeText(ChatActivity.this, "密码已修改", Toast.LENGTH_SHORT).show();
                return;
            }
            setWaiting(false);
            String message;
            switch (result) {
                case "invalid_credentials": message = "当前密码不正确"; break;
                case "invalid_request": message = "服务器未接受修改密码请求，请确认服务端已更新"; break;
                default: message = statusText(result);
            }
            feedback(status, message, true);
        }

        void clear() {
            current.setText("");
            replacement.setText("");
            confirm.setText("");
        }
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

    private void showFriendsMenu() {
        if (screen != null) {
            showFriendsMenuNext();
            return;
        }
        new AlertDialog.Builder(this).setTitle("好友")
                .setItems(new String[]{"查看好友", "添加好友", "删除好友"}, (dialog, which) -> {
                    if (which == 0) requestSocial(Request.FRIENDS, json("op", "friends", "token", token));
                    else promptFriend(which == 1 ? "添加好友" : "删除好友",
                            which == 1 ? Request.FRIEND_ADD : Request.FRIEND_REMOVE);
                }).show();
    }

    private void showFriendsMenuNext() {
        new AlertDialog.Builder(this).setTitle("好友")
                .setItems(new String[]{"查看好友", "发送好友请求", "好友请求", "删除好友"}, (dialog, which) -> {
                    if (which == 0) requestSocial(Request.FRIENDS, json("op", "friends", "token", token));
                    else if (which == 1) promptFriend("发送好友请求", Request.FRIEND_REQUEST);
                    else if (which == 2) requestSocial(Request.FRIEND_REQUESTS,
                            json("op", "friend_requests", "token", token));
                    else promptFriend("删除好友", Request.FRIEND_REMOVE);
                }).show();
    }

    private void promptFriend(String title, Request request) {
        EditText input = ui.input("字母、数字或下划线", USER_INPUT);
        LinearLayout form = ui.column();
        ui.pad(form, 22, 8, 22, 0);
        field(form, "用户名", input, 8);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(title).setView(form)
                .setNegativeButton("取消", null).setPositiveButton("确定", null).create();
        showDialog(dialog);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String user = value(input).trim();
            if (!USERNAME.matcher(user).matches()) { input.setError("用户名格式不正确"); return; }
            dialog.dismiss();
            String op = request == Request.FRIEND_REQUEST ? "friend_request"
                    : (request == Request.FRIEND_ADD ? "friend_add" : "friend_remove");
            requestSocial(request, json("op", op,
                    "token", token, "user", user));
        });
    }

    private void showGroupsMenu() {
        new AlertDialog.Builder(this).setTitle("群组")
                .setItems(new String[]{"查看群组", "创建群组", "添加成员", "移除成员"}, (dialog, which) -> {
                    if (which == 0) requestSocial(Request.GROUPS, json("op", "groups", "token", token));
                    else if (which == 1) promptGroupCreate();
                    else if (which == 2 || which == 3)
                        selectGroupFor(which == 2 ? Request.GROUP_ADD : Request.GROUP_REMOVE);
                }).show();
    }

    private void promptGroupCreate() {
        EditText input = ui.input("最多 64 个字符", USER_INPUT);
        LinearLayout form = ui.column();
        ui.pad(form, 22, 8, 22, 0);
        field(form, "群组名称", input, 8);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("创建群组").setView(form)
                .setNegativeButton("取消", null).setPositiveButton("创建", null).create();
        showDialog(dialog);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = value(input).trim();
            if (name.isEmpty() || name.length() > 64) { input.setError("群组名称长度为 1–64"); return; }
            dialog.dismiss();
            requestSocial(Request.GROUP_CREATE, json("op", "group_create", "token", token, "name", name));
        });
    }

    private void selectGroupFor(Request action) {
        pendingGroupAction = action;
        requestSocial(Request.GROUPS, json("op", "groups", "token", token));
    }

    private void promptGroupMember(Request request, long groupId) {
        LinearLayout form = ui.column();
        ui.pad(form, 22, 8, 22, 0);
        EditText user = ui.input("字母、数字或下划线", USER_INPUT);
        field(form, "成员用户名", user, 8);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(request == Request.GROUP_ADD ? "添加群成员" : "移除群成员")
                .setView(form).setNegativeButton("取消", null).setPositiveButton("确定", null).create();
        showDialog(dialog);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String member = value(user).trim();
            if (!USERNAME.matcher(member).matches()) { user.setError("请输入有效的用户名"); return; }
            dialog.dismiss();
            JSONObject requestJson = json("op", request == Request.GROUP_ADD ? "group_add" : "group_remove",
                    "token", token, "user", member);
            try { requestJson.put("group_id", groupId); } catch (JSONException e) { entryStatus("请求格式错误", true); return; }
            requestSocial(request, requestJson);
        });
    }

    private void promptGroupMessage() {
        LinearLayout form = ui.column();
        ui.pad(form, 22, 8, 22, 0);
        EditText id = ui.input("群组编号", InputType.TYPE_CLASS_NUMBER);
        EditText message = ui.input("输入群消息", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        message.setSingleLine(false);
        message.setMaxLines(4);
        field(form, "群组编号", id, 8);
        field(form, "消息", message, 8);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("发送群消息").setView(form)
                .setNegativeButton("取消", null).setPositiveButton("发送", null).create();
        showDialog(dialog);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            long group;
            try { group = Long.parseLong(value(id).trim()); } catch (NumberFormatException e) { group = 0; }
            String text = value(message);
            if (group <= 0 || text.isEmpty() || byteLength(text) > 4096) {
                message.setError("请输入有效群组编号和不超过 4096 字节的消息");
                return;
            }
            dialog.dismiss();
            JSONObject requestJson = json("op", "group_send", "token", token, "text", text);
            try { requestJson.put("group_id", group); } catch (JSONException e) { return; }
            requestSocial(Request.GROUP_SEND, requestJson);
        });
    }

    private void requestSocial(Request request, JSONObject payload) {
        if (connection == null || pending != null) return;
        try {
            connection.send(payload);
            pending = request;
        } catch (IllegalArgumentException | IllegalStateException e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void startHeartbeat() {
        heartbeatHandler.removeCallbacks(heartbeat);
        heartbeatHandler.postDelayed(heartbeat, 60_000L);
    }

    private void sendHeartbeat() {
        if (connection != null && !token.isEmpty() && pending == null) {
            try {
                connection.send(json("op", "ping", "token", token));
                pending = Request.PING;
            } catch (IllegalArgumentException | IllegalStateException ignored) {
                // The connection callback reports the actual disconnect reason.
            }
        }
        if (connection != null) heartbeatHandler.postDelayed(heartbeat, 60_000L);
    }

    private void completeSocial(Request request, JSONObject frame) {
        String status = frame.optString("status");
        if (request == Request.FRIENDS) {
            JSONArray values = frame.optJSONArray("friends");
            if (screen == Screen.CONTACTS) {
                for (int i = 0; values != null && i < values.length(); ++i) {
                    String name = values.optString(i);
                    if (USERNAME.matcher(name).matches()) thread(name);
                }
                requestSocial(Request.FRIEND_STATUS, json("op", "friend_status", "token", token));
                return;
            }
            showFriendsList(values);
            return;
        }
        if (request == Request.FRIEND_STATUS) {
            JSONArray values = frame.optJSONArray("friends");
            onlineFriends.clear();
            for (int i = 0; values != null && i < values.length(); ++i) {
                JSONObject item = values.optJSONObject(i);
                if (item != null) onlineFriends.put(item.optString("user"), item.optBoolean("online"));
            }
            if (contactsLoaded && screen == Screen.CONTACTS) {
                show(Screen.CONTACTS);
                return;
            }
            requestSocial(Request.GROUPS, json("op", "groups", "token", token));
            return;
        }
        if (request == Request.FRIEND_REQUESTS) {
            if (screen == Screen.CONTACTS || screen == Screen.DISCOVER) {
                JSONArray requests = frame.optJSONArray("requests");
                pendingFriendRequests = requests == null ? 0 : requests.length();
                if (friendRequestSummary != null) {
                    friendRequestSummary.setText(pendingFriendRequests == 0
                            ? "暂无待处理的好友申请" : pendingFriendRequests + " 条好友申请待处理");
                    friendRequestSummary.setTextColor(pendingFriendRequests == 0 ? MUTED : ACCENT);
                }
                return;
            }
            showFriendRequests(frame.optJSONArray("requests"));
            return;
        }
        if (request == Request.HISTORY_CHAT || request == Request.HISTORY_GROUP) {
            JSONArray history = frame.optJSONArray("messages");
            if ("ok".equals(status) && history != null) {
                if (request == Request.HISTORY_CHAT && selected != null) {
                    selected.messages.clear();
                    for (int i = 0; i < history.length(); ++i) {
                        JSONObject item = history.optJSONObject(i);
                        if (item == null) continue;
                        String from = item.optString("from");
                        Message message = new Message(item.optString("text"),
                                account.equals(from), item.optLong("time"), item.optLong("id"));
                        message.read = true;
                        selected.messages.addLast(message);
                    }
                    selected.historyLoaded = true;
                    refreshMessages(true);
                    sendReadReceipt(selected.user);
                } else if (request == Request.HISTORY_GROUP && selectedGroup != null) {
                    selectedGroup.messages.clear();
                    for (int i = 0; i < history.length(); ++i) {
                        JSONObject item = history.optJSONObject(i);
                        if (item == null) continue;
                        String from = item.optString("from");
                        String text = account.equals(from) ? item.optString("text")
                                : from + "：" + item.optString("text");
                        selectedGroup.messages.addLast(new Message(text, account.equals(from),
                                item.optLong("time"), item.optLong("id")));
                    }
                    selectedGroup.historyLoaded = true;
                    refreshGroupMessages(true);
                }
            } else if (!"ok".equals(status)) {
                Toast.makeText(this, statusText(status), Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (request == Request.GROUPS) {
            JSONArray groups = frame.optJSONArray("groups");
            if (screen == Screen.CONTACTS) {
                for (int i = 0; groups != null && i < groups.length(); ++i) {
                    String value = groups.optString(i);
                    int separator = value.indexOf(':');
                    if (separator <= 0) continue;
                    try {
                        groupThread(Long.parseLong(value.substring(0, separator)), value.substring(separator + 1));
                    } catch (NumberFormatException ignored) { }
                }
                contactsLoaded = true;
                show(Screen.CONTACTS);
                return;
            }
            if (pendingGroupAction != null) {
                Request action = pendingGroupAction;
                pendingGroupAction = null;
                showGroupSelector(groups, action);
            } else showGroupsList(groups);
            return;
        }
        String message = "ok".equals(status) ? "操作成功" : statusText(status);
        if ((request == Request.FRIEND_ACCEPT || request == Request.FRIEND_REJECT)
                && "ok".equals(status)) {
            contactsLoaded = false;
            onlineFriends.clear();
            if (screen == Screen.CONTACTS) show(Screen.CONTACTS);
        }
        if (request == Request.GROUP_CREATE && "ok".equals(status))
            message = "群组已创建，编号：" + frame.optLong("group_id");
        if (request == Request.GROUP_SEND
                && ("queued".equals(status) || "offline".equals(status))) {
            completeGroupSend(frame.optLong("message_id"));
            message = "群消息已发送";
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private void showFriendRequests(JSONArray values) {
        if (values == null || values.length() == 0) {
            new AlertDialog.Builder(this).setTitle("好友请求")
                    .setMessage("暂无待处理的好友请求")
                    .setPositiveButton("确定", null).show();
            return;
        }
        String[] names = new String[values.length()];
        for (int i = 0; i < values.length(); ++i) names[i] = values.optString(i);
        new AlertDialog.Builder(this).setTitle("好友请求")
                .setItems(names, (dialog, which) -> {
                    String requester = names[which];
                    new AlertDialog.Builder(this).setTitle("新的好友请求")
                            .setMessage("是否接受 " + requester + " 的请求？")
                            .setPositiveButton("接受", (d, w) -> requestSocial(Request.FRIEND_ACCEPT,
                                    json("op", "friend_accept", "token", token, "user", requester)))
                            .setNegativeButton("拒绝", (d, w) -> requestSocial(Request.FRIEND_REJECT,
                                    json("op", "friend_reject", "token", token, "user", requester)))
                            .setNeutralButton("取消", null).show();
                }).setNegativeButton("关闭", null).show();
    }

    private void showFriendsList(JSONArray values) {
        if (values == null || values.length() == 0) {
            new AlertDialog.Builder(this).setTitle("我的好友")
                    .setMessage("还没有好友，先添加一个吧")
                    .setPositiveButton("添加好友", (d, w) -> promptFriend("添加好友", Request.FRIEND_ADD)).show();
            return;
        }
        String[] names = new String[values.length()];
        for (int i = 0; i < values.length(); ++i) names[i] = values.optString(i);
        new AlertDialog.Builder(this).setTitle("我的好友 · 点击开始私聊").setItems(names, (d, which) -> {
            if (screen == Screen.INBOX) openChat(thread(names[which]));
        }).setNeutralButton("添加好友", (d, w) -> promptFriend("添加好友", Request.FRIEND_ADD))
                .setNegativeButton("关闭", null).show();
    }

    private void showGroupsList(JSONArray values) {
        if (values == null || values.length() == 0) {
            new AlertDialog.Builder(this).setTitle("我的群组")
                    .setMessage("还没有群组，先创建一个吧")
                    .setPositiveButton("创建群组", (d, w) -> promptGroupCreate()).show();
            return;
        }
        String[] labels = new String[values.length()];
        long[] ids = new long[values.length()];
        for (int i = 0; i < values.length(); ++i) {
            String value = values.optString(i);
            int separator = value.indexOf(':');
            try { ids[i] = Long.parseLong(separator > 0 ? value.substring(0, separator) : value); }
            catch (NumberFormatException e) { ids[i] = 0; }
            labels[i] = separator > 0 ? value.substring(separator + 1) : value;
        }
        new AlertDialog.Builder(this).setTitle("我的群组 · 点击进入群聊").setItems(labels, (d, which) -> {
            if (ids[which] > 0 && screen == Screen.INBOX) openGroup(ids[which], labels[which]);
        }).setNegativeButton("关闭", null).show();
    }

    private void showGroupSelector(JSONArray values, Request action) {
        if (values == null || values.length() == 0) {
            Toast.makeText(this, "请先创建一个群组", Toast.LENGTH_LONG).show();
            return;
        }
        String[] labels = new String[values.length()];
        long[] ids = new long[values.length()];
        for (int i = 0; i < values.length(); ++i) {
            String value = values.optString(i);
            int separator = value.indexOf(':');
            try { ids[i] = Long.parseLong(separator > 0 ? value.substring(0, separator) : value); }
            catch (NumberFormatException e) { ids[i] = 0; }
            labels[i] = separator > 0 ? value.substring(separator + 1) : value;
        }
        new AlertDialog.Builder(this).setTitle(action == Request.GROUP_ADD ? "选择要添加成员的群组" : "选择要移除成员的群组")
                .setItems(labels, (d, which) -> {
                    if (ids[which] > 0) promptGroupMember(action, ids[which]);
                }).setNegativeButton("取消", null).show();
    }

    private void showDialog(AlertDialog dialog) {
        activeDialog = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (activeDialog == dialog) activeDialog = null;
            if (passwordChange != null && passwordChange.dialog == dialog) {
                passwordChange.clear();
                passwordChange = null;
            }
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
        if (!thread.historyLoaded)
            requestSocial(Request.HISTORY_CHAT, json("op", "history", "token", token, "peer", thread.user));
    }

    private void openGroup(long id, String name) {
        selectedGroup = groupConversations.get(id);
        if (selectedGroup == null) {
            selectedGroup = new GroupConversation(id, name);
            groupConversations.put(id, selectedGroup);
        }
        selectedGroup.unread = 0;
        show(Screen.GROUP_CHAT);
        if (!selectedGroup.historyLoaded) {
            JSONObject history = json("op", "history", "token", token);
            try {
                history.put("group_id", id);
                requestSocial(Request.HISTORY_GROUP, history);
            } catch (JSONException e) {
                Toast.makeText(this, "历史记录请求格式错误", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void buildGroupChat() {
        LinearLayout header = ui.row();
        header.setBackgroundColor(WHITE);
        header.setElevation(ui.dp(3));
        ui.pad(header, 12, 8, 16, 8);
        Button back = ui.button("‹", false, v -> returnToInbox());
        back.setTextSize(27);
        back.setContentDescription("返回会话列表");
        header.addView(back);
        TextView avatar = ui.avatar(selectedGroup.name, 40);
        header.addView(avatar);
        LinearLayout identity = ui.column();
        ui.pad(identity, 10, 0, 0, 0);
        header.addView(identity, new LinearLayout.LayoutParams(0, -2, 1));
        ui.add(identity, preview(selectedGroup.name, 19, INK, true), 0);
        ui.add(identity, ui.text("群聊 · 编号 " + selectedGroup.id, 12, MUTED, false), 0);
        ui.add(page, header, 0);
        divider();

        messageScroll = new ScrollView(this);
        messages = ui.column();
        ui.pad(messages, 16, 14, 16, 16);
        messageScroll.addView(messages, new ScrollView.LayoutParams(-1, -2));
        page.addView(messageScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        divider();

        LinearLayout footer = ui.column();
        footer.setBackgroundColor(SURFACE);
        footer.setElevation(ui.dp(4));
        ui.pad(footer, 12, 8, 12, 10);
        chatNotice = feedback();
        ui.add(footer, chatNotice, 0);
        LinearLayout actions = ui.row();
        composer = ui.input("输入群消息", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        composer.setSingleLine(false);
        composer.setMaxLines(4);
        composer.setText(selectedGroup.draft);
        actions.addView(composer, new LinearLayout.LayoutParams(0, -2, 1));
        send = ui.button("发送", true, v -> sendGroupMessage());
        LinearLayout.LayoutParams sendSize = new LinearLayout.LayoutParams(-2, -2);
        sendSize.leftMargin = ui.dp(8);
        actions.addView(send, sendSize);
        ui.add(footer, actions, 4);
        ui.add(page, footer, 0);
        renderGroupComposer();
        refreshGroupMessages(true);
    }

    private void refreshGroupMessages(boolean scrollToBottom) {
        messages.removeAllViews();
        if (selectedGroup.messages.isEmpty()) {
            TextView empty = ui.text("还没有群消息", 14, MUTED, false);
            empty.setGravity(Gravity.CENTER);
            ui.add(messages, empty, 16);
        }
        for (Message message : selectedGroup.messages) {
            LinearLayout line = ui.row();
            line.setGravity(message.outgoing ? Gravity.END : Gravity.START);
            LinearLayout bubble = ui.column();
            bubble.setBackground(ui.rounded(message.outgoing ? MINT : WHITE, 17, message.outgoing ? 0 : LINE));
            bubble.setElevation(ui.dp(1));
            ui.pad(bubble, 13, 8, 13, 8);
            TextView content = ui.text(message.text, 16, INK, false);
            content.setMaxWidth(ui.dp(Math.max(120, Math.min(400,
                    getResources().getConfiguration().screenWidthDp - 110))));
            ui.add(bubble, content, 0);
            ui.add(bubble, ui.text(time(message), 11, MUTED, false), 2);
            line.addView(bubble, new LinearLayout.LayoutParams(-2, -2));
            ui.add(messages, line, 8);
        }
        if (scrollToBottom) messageScroll.post(() -> messageScroll.scrollTo(0, messages.getHeight()));
    }

    private void renderGroupComposer() {
        boolean sending = pendingGroup == selectedGroup;
        composer.setEnabled(!sending);
        ui.enabled(send, pending == null);
        String message = sending ? "发送中…" : selectedGroup.error;
        feedback(chatNotice, message, !sending && !message.isEmpty());
    }

    private void sendGroupMessage() {
        if (connection == null || pending != null) return;
        String text = value(composer);
        if (text.isEmpty() || byteLength(text) > 4096) {
            selectedGroup.error = "消息正文须为 1–4096 个 UTF-8 字节";
            renderGroupComposer();
            return;
        }
        try {
            JSONObject request = json("op", "group_send", "token", token, "text", text);
            request.put("group_id", selectedGroup.id);
            connection.send(request);
            selectedGroup.draft = text;
            selectedGroup.error = "";
            pendingGroup = selectedGroup;
            pendingText = text;
            pending = Request.GROUP_SEND;
        } catch (JSONException | IllegalArgumentException | IllegalStateException e) {
            selectedGroup.error = e.getMessage();
        }
        renderGroupComposer();
    }

    private void completeGroupSend(long messageId) {
        if (pendingGroup == null) return;
        pendingGroup.messages.addLast(new Message(pendingText, true, 0, messageId));
        pendingGroup.draft = "";
        pendingGroup.error = "";
        if (screen == Screen.GROUP_CHAT && selectedGroup == pendingGroup) {
            composer.setText("");
            refreshGroupMessages(true);
        }
        if (screen == Screen.INBOX) refreshInbox();
        pendingGroup = null;
        pendingText = "";
    }

    private void buildChat() {
        LinearLayout header = ui.row();
        header.setBackgroundColor(WHITE);
        header.setElevation(ui.dp(3));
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
        identity.removeAllViews();
        ui.add(identity, title, 0);
        boolean online = Boolean.TRUE.equals(onlineFriends.get(selected.user));
        ui.add(identity, ui.text(online ? "在线" : "离线", 12, online ? ACCENT : MUTED, false), 3);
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
        footer.setBackgroundColor(SURFACE);
        footer.setElevation(ui.dp(4));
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
        composer.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            public void onTextChanged(CharSequence text, int start, int before, int count) {
                sendTyping(text.length() > 0);
            }
            public void afterTextChanged(Editable text) { }
        });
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
            bubble.setElevation(ui.dp(1));
            ui.pad(bubble, 13, 8, 13, 8);
            TextView content = ui.text(message.text, 16, INK, false);
            int available = getResources().getConfiguration().screenWidthDp;
            content.setMaxWidth(ui.dp(Math.max(120, Math.min(400, available - 110))));
            content.setTextIsSelectable(true);
            ui.add(bubble, content, 0);
            String meta = message.outgoing ? (message.read ? "已读 · " : "已发送 · ") + time(message)
                    : time(message);
            TextView timestamp = ui.text(meta, 11, MUTED, false);
            timestamp.setGravity(message.outgoing ? Gravity.END : Gravity.START);
            ui.add(bubble, timestamp, 2);
            if (!message.outgoing) {
                TextView senderAvatar = ui.avatar(selected.user, 28);
                LinearLayout.LayoutParams avatarParams = (LinearLayout.LayoutParams) senderAvatar.getLayoutParams();
                avatarParams.rightMargin = ui.dp(7);
                line.addView(senderAvatar, avatarParams);
            }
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

    private void addMessage(Conversation thread, Message message) {
        if (thread.messages.size() >= MAX_MESSAGES) thread.messages.removeFirst();
        thread.messages.addLast(message);
        conversations.remove(thread.user);
        conversations.put(thread.user, thread);
        if (screen == Screen.INBOX) refreshInbox();
        if (screen == Screen.CHAT && selected == thread) {
            int distance = messages.getHeight() - messageScroll.getHeight() - messageScroll.getScrollY();
            refreshMessages(message.outgoing || distance < ui.dp(56));
        }
    }

    private void addMessage(Conversation thread, String text, boolean outgoing) {
        addMessage(thread, new Message(text, outgoing));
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
        hideKeyboard();
        int current = ++generation;
        connection = new ChatConnection(new ChatConnection.Listener() {
            private void update(Runnable action) {
                runOnUiThread(() -> { if (current == generation) action.run(); });
            }

            @Override public void connected() {
                update(() -> {
                    loadRemembered(current);
                });
            }

            @Override public void frame(JSONObject frame) { update(() -> receive(frame)); }

            @Override public void disconnected(String reason) { update(() -> finishSession(reason)); }
        });
        connection.connect(address, SERVER_PORT);
        entryStatus("正在建立 TLS 连接…", false);
    }

    private void loadRemembered(int generationAtConnect) {
        String endpoint = endpoint();
        CREDENTIAL_IO.execute(() -> {
            try {
                RememberedLogin.Entry saved = rememberedLogin.read(endpoint);
                runOnUiThread(() -> openLogin(generationAtConnect, saved, ""));
            } catch (IOException | GeneralSecurityException | ProviderException e) {
                runOnUiThread(() -> openLogin(generationAtConnect, null, "无法读取已记住的密码，请手动输入"));
            }
        });
    }

    private void openLogin(int generationAtConnect, RememberedLogin.Entry saved, String message) {
        if (generationAtConnect != generation) return;
        remembered = saved;
        account = saved == null ? "" : saved.username;
        entryMessage = message;
        entryError = !message.isEmpty();
        signingUp = false;
        show(Screen.AUTH);
    }

    private String endpoint() { return address + ":" + endpointPort; }

    private void saveRemembered(String secret, boolean rotating) {
        String endpoint = endpoint();
        String user = account;
        int current = generation;
        CREDENTIAL_IO.execute(() -> {
            try {
                rememberedLogin.save(endpoint, user, secret);
            } catch (IOException | GeneralSecurityException | ProviderException e) {
                if (rotating) rememberedLogin.forget(endpoint);
                credentialNotice(current, "无法记住" + (rotating ? "新密码" : "密码"));
            }
        });
    }

    private void credentialNotice(int current, String text) {
        runOnUiThread(() -> {
            if (current == generation) Toast.makeText(this, text, Toast.LENGTH_LONG).show();
        });
    }

    private void authenticate() {
        if (connection == null || pending != null || screen != Screen.AUTH) return;
        account = value(username).trim();
        String secret = value(password);
        if (!USERNAME.matcher(account).matches()) {
            entryStatus("用户名限 1–32 个字母、数字或下划线", true);
            return;
        }
        if (!validPassword(secret)) {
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

    private void sendTyping(boolean active) {
        if (connection == null || token.isEmpty() || selected == null || pending != null) return;
        long now = System.currentTimeMillis();
        if (active && now - lastTypingSent < 900L) return;
        try {
            JSONObject typing = json("op", "typing", "token", token, "to", selected.user);
            typing.put("active", active);
            connection.send(typing);
            lastTypingSent = now;
        } catch (JSONException | IllegalArgumentException | IllegalStateException ignored) { }
    }

    private void sendReadReceipt(String user) {
        if (connection == null || token.isEmpty() || pending != null || !USERNAME.matcher(user).matches()) return;
        try {
            connection.send(json("op", "message_read", "token", token, "to", user));
        } catch (IllegalArgumentException | IllegalStateException ignored) { }
    }

    private GroupConversation groupThread(long id) {
        GroupConversation existing = groupConversations.get(id);
        if (existing != null) return existing;
        GroupConversation created = new GroupConversation(id, "群组 " + id);
        groupConversations.put(id, created);
        return created;
    }

    private GroupConversation groupThread(long id, String name) {
        GroupConversation existing = groupConversations.get(id);
        if (existing != null) return existing;
        GroupConversation created = new GroupConversation(id, name);
        groupConversations.put(id, created);
        return created;
    }

    private void receive(JSONObject frame) {
        if (frame.has("event")) {
            String from = frame.optString("from");
            if (!token.isEmpty() && "typing".equals(frame.optString("event"))
                    && screen == Screen.CHAT && selected != null && selected.user.equals(from)) {
                boolean active = frame.optBoolean("active", true);
                heartbeatHandler.removeCallbacks(clearTyping);
                feedback(chatNotice, active ? "对方正在输入…" : "", false);
                if (active) heartbeatHandler.postDelayed(clearTyping, 2500L);
                return;
            }
            if (!token.isEmpty() && "message_read".equals(frame.optString("event"))) {
                Conversation thread = conversations.get(from);
                if (thread != null) {
                    for (Message message : thread.messages) if (message.outgoing) message.read = true;
                    if (screen == Screen.CHAT && selected == thread) refreshMessages(false);
                    else if (screen == Screen.INBOX) refreshInbox();
                }
                return;
            }
            if (!token.isEmpty() && "friend_request".equals(frame.optString("event"))) {
                Toast.makeText(this, from + " 发来了好友请求", Toast.LENGTH_LONG).show();
                return;
            }
            if (!token.isEmpty() && "group_message".equals(frame.optString("event"))) {
                long groupId = frame.optLong("group_id");
                GroupConversation group = groupThread(groupId);
                group.messages.addLast(new Message(from + "：" + frame.optString("text"), false));
                if (screen == Screen.GROUP_CHAT && selectedGroup == group) {
                    refreshGroupMessages(true);
                } else {
                    group.unread = Math.min(100, group.unread + 1);
                    if (screen == Screen.INBOX) refreshInbox();
                    else Toast.makeText(this, "群组 " + groupId + " 收到新消息", Toast.LENGTH_LONG).show();
                }
            }
            if (!token.isEmpty() && "message".equals(frame.optString("event")) && USERNAME.matcher(from).matches()) {
                Conversation thread = thread(from);
                if (selected != thread) thread.unread = Math.min(100, thread.unread + 1);
                addMessage(thread, new Message(frame.optString("text"), false, 0,
                        frame.optLong("id")));
                if (screen == Screen.CHAT && selected == thread) sendReadReceipt(from);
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
                    String registeredPassword = value(password);
                    signingUp = false;
                    entryMessage = "注册成功，请点击登录";
                    entryError = false;
                    show(Screen.AUTH);
                    // Registration and login use the same secret. Keep it only in
                    // the current Activity so the user can submit login directly.
                    password.setText(registeredPassword);
                } else entryStatus(statusText(status), true);
                break;
            case LOGIN:
                String sessionToken = frame.optString("token");
                if ("ok".equals(status) && !sessionToken.isEmpty()) {
                    token = sessionToken;
                    startHeartbeat();
                    rememberAccount = rememberPassword.isChecked();
                    if (rememberAccount) saveRemembered(value(password), false);
                    remembered = null;
                    password.setText("");
                    show(Screen.INBOX);
                } else entryStatus(statusText(status), true);
                break;
            case SEND:
                completeSend(frame);
                break;
            case CHANGE_PASSWORD:
                if (passwordChange != null) passwordChange.complete(status);
                break;
            case PING:
                if (screen == Screen.CONTACTS && contactsLoaded && pending == null)
                    requestSocial(Request.FRIEND_STATUS, json("op", "friend_status", "token", token));
                break;
            case FRIEND_ADD:
            case FRIEND_REQUEST:
            case FRIEND_REQUESTS:
            case FRIEND_ACCEPT:
            case FRIEND_REJECT:
            case FRIEND_REMOVE:
            case FRIENDS:
            case FRIEND_STATUS:
            case GROUP_CREATE:
            case GROUP_ADD:
            case GROUP_REMOVE:
            case GROUPS:
            case GROUP_SEND:
            case HISTORY_CHAT:
            case HISTORY_GROUP:
                completeSocial(request, frame);
                break;
        }
    }

    private void completeSend(JSONObject frame) {
        String status = frame.optString("status");
        long messageId = frame.optLong("message_id");
        Conversation thread = pendingThread;
        String text = pendingText;
        pendingThread = null;
        pendingText = "";
        if ("queued".equals(status)) {
            thread.draft = "";
            if (screen == Screen.CHAT && selected == thread) composer.setText("");
            addMessage(thread, new Message(text, true, 0, messageId));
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
            case "already_exists": return "记录已经存在";
            case "not_found": return "账号、关系或群组不存在";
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
        heartbeatHandler.removeCallbacks(heartbeat);
        boolean changeUnconfirmed = pending == Request.CHANGE_PASSWORD;
        if (activeDialog != null) activeDialog.dismiss();
        hideKeyboard();
        connection = null;
        pending = null;
        pendingThread = null;
        pendingText = "";
        token = "";
        account = "";
        remembered = null;
        rememberAccount = false;
        if (password != null) password.setText("");
        selected = null;
        selectedGroup = null;
        conversations.clear();
        groupConversations.clear();
        onlineFriends.clear();
        contactsLoaded = false;
        entryMessage = changeUnconfirmed ? reason + "，无法确认密码是否已修改" : reason;
        entryError = !"已断开".equals(reason);
        show(Screen.CONNECT);
    }

    private void returnToInbox() {
        if (screen == Screen.GROUP_CHAT) {
            selectedGroup.draft = value(composer);
            selectedGroup = null;
            hideKeyboard();
            show(Screen.INBOX);
            return;
        }
        selected.draft = value(composer);
        selected = null;
        hideKeyboard();
        show(Screen.INBOX);
    }

    private void goBack() {
        switch (screen) {
            case CHAT: returnToInbox(); break;
            case GROUP_CHAT: returnToInbox(); break;
            case CONTACTS: show(Screen.INBOX); break;
            case DISCOVER: show(Screen.INBOX); break;
            case ME: show(Screen.INBOX); break;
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

    private static boolean validPassword(String value) {
        int bytes = byteLength(value);
        return bytes >= 12 && bytes <= 128;
    }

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
        heartbeatHandler.removeCallbacks(heartbeat);
        if (activeDialog != null) activeDialog.dismiss();
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        }
        if (connection != null) connection.close();
        super.onDestroy();
    }
}
