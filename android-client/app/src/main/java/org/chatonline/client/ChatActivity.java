package org.chatonline.client;

import static org.chatonline.client.ChatUi.*;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.text.method.PasswordTransformationMethod;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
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
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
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
    private enum InboxFilter {
        ALL("全部", "暂无会话"),
        UNREAD("未读", "没有未读会话"),
        ATTENTION("待处理", "没有待处理会话");

        final String label, empty;

        InboxFilter(String label, String empty) {
            this.label = label;
            this.empty = empty;
        }

        boolean includes(InboxEntry entry) {
            switch (this) {
                case UNREAD: return entry.unread() > 0;
                case ATTENTION: return entry.hasDraft() || !entry.queued.isEmpty();
                default: return true;
            }
        }
    }

    private enum Request { REGISTER, LOGIN, SEND, PING, CHANGE_PASSWORD,
        FRIEND_ADD, FRIEND_REQUEST, FRIEND_REQUESTS, FRIEND_ACCEPT, FRIEND_REJECT,
        FRIEND_REMOVE, FRIENDS, GROUP_CREATE, GROUP_ADD, GROUP_REMOVE, GROUPS, GROUP_SEND,
        HISTORY_CHAT, HISTORY_GROUP, FRIEND_STATUS, OPEN_REQUESTS, SYNC_ROOMS, SYNC, OUTBOX_SEND,
        GROUP_INFO, GROUP_RENAME, RETRACT, ASSET, RECEIPTS_STATE }

    private static final class Message {
        long id;
        String text;
        final boolean outgoing;
        boolean read;
        boolean delivered;
        boolean retracted;
        String sender = "";
        String attachmentName;
        long attachmentSize;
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
            if (seconds > 0) this.time.setTime(seconds * 1000L);
        }

        Message(String text, boolean outgoing, long seconds, long id) {
            this(text, outgoing, seconds);
            this.id = id;
        }

        static Message group(String text, String sender, boolean outgoing, boolean retracted, long seconds, long id) {
            Message message = new Message(retracted ? "消息已撤回" : text, outgoing, seconds, id);
            message.sender = sender;
            message.retracted = retracted;
            return message;
        }

        String summaryText() {
            if (retracted) return text;
            return (outgoing ? "你：" : sender.isEmpty() ? "" : sender + "：") + text;
        }

        Object timelineKey() {
            return id > 0 ? Long.valueOf(id) : this;
        }
    }

    private static final class Conversation {
        final String user;
        final ArrayDeque<Message> messages = new ArrayDeque<>();
        int unread;
        String draft = "";
        String error = "";
        boolean historyLoaded;
        boolean hasOlder;
        long deliveredThrough, readThrough, localReadThrough, syncThrough;
        long receiptRequested, receivedRequested;

        Conversation(String user) { this.user = user; }
    }

    private static final class GroupConversation {
        final long id;
        String name;
        final ArrayDeque<Message> messages = new ArrayDeque<>();
        int unread;
        String draft = "";
        String error = "";
        boolean historyLoaded;
        boolean hasOlder;

        GroupConversation(long id, String name) { this.id = id; this.name = name; }
    }

    private static final class InboxEntry {
        final Conversation conversation;
        final GroupConversation group;
        final String key;
        final String draft;
        final List<ChatStore.Outgoing> queued;
        final long activity;

        InboxEntry(Conversation conversation, GroupConversation group, ChatStore.InboxState local, String fallback) {
            this.conversation = conversation;
            this.group = group;
            this.key = group == null ? ChatStore.conversation(conversation.user, 0) : ChatStore.conversation("", group.id);
            this.draft = local == null ? fallback : local.draft;
            this.queued = local == null ? Collections.emptyList() : local.outgoing;
            Message last = last();
            this.activity = last == null ? 0L : last.time.getTime();
        }

        boolean isGroup() { return group != null; }

        String title() { return isGroup() ? group.name : conversation.user; }

        int unread() { return isGroup() ? group.unread : conversation.unread; }

        Message last() { return isGroup() ? group.messages.peekLast() : conversation.messages.peekLast(); }

        boolean failed() {
            for (ChatStore.Outgoing item : queued) if (item.failed) return true;
            return false;
        }

        boolean pending() {
            for (ChatStore.Outgoing item : queued) if (!item.failed) return true;
            return false;
        }

        boolean hasDraft() { return !draft.trim().isEmpty(); }

        boolean needsAttention() { return unread() > 0 || !queued.isEmpty() || hasDraft(); }
    }

    private final Map<String, Conversation> conversations = new LinkedHashMap<>();
    private final Map<Long, GroupConversation> groupConversations = new LinkedHashMap<>();
    private final Map<String, Boolean> onlineFriends = new LinkedHashMap<>();
    private final java.util.Set<String> contacts = new java.util.LinkedHashSet<>();
    private final java.util.Set<Long> rooms = new java.util.LinkedHashSet<>();
    private final Map<Long,Long> roomStarts = new LinkedHashMap<>();
    private final Set<String> pinnedConversations = new LinkedHashSet<>();
    private final Set<String> mutedConversations = new LinkedHashSet<>();
    private boolean muteStateLoaded;
    private final Map<InboxFilter, Button> inboxFilters = new EnumMap<>(InboxFilter.class);
    private InboxFilter inboxFilter = InboxFilter.ALL;
    private String inboxQuery = "";
    private java.util.Set<Long> hiddenMessages = new java.util.HashSet<>();
    private ChatUi ui;
    private RememberedLogin rememberedLogin;
    private RememberedLogin.Entry remembered;
    private LinearLayout page, inbox, messages, attachmentProgress;
    private ScrollView inboxScroll;
    private TimelinePane timelinePane;
    private EditText username, password, composer, conversationSearch;
    private CheckBox rememberPassword;
    private Button primary, secondary, send;
    private TextView notice, chatNotice, inboxSummary, friendRequestSummary, attachmentStatus;
    private ProgressBar attachmentBar;
    private Screen screen;
    private OnBackInvokedCallback backCallback;
    private AlertDialog activeDialog;
    private PasswordChange passwordChange;
    private Conversation selected, pendingThread;
    private GroupConversation selectedGroup, pendingGroup;
    private ChatConnection connection;
    private ChatStore chatStore;
    private boolean reliableSend, accountSync, receipts, historyPaging, restoreCache, roomsDirty, roomDetails;
    private boolean canRetract;
    private boolean attachments;
    private AttachmentTransfer transfer, downloadReady;
    private String pickerPeer;
    private long pickerGroup;
    private int pickerGeneration;
    private static final int PICK_ATTACHMENT = 41, SAVE_ATTACHMENT = 42;
    private static final String CHAT_CHANNEL = "chat_updates";
    private static final String NOTICE_SCOPE = "notice_scope";
    private static final int CHAT_NOTIFICATION_ID = 1;
    private boolean foreground;
    private boolean recoveringSession;
    private Request pending;
    private int passiveResponses;
    private ChatStore.Outgoing sendingItem;
    private final Runnable responseTimeout = () -> {
        if (connection != null && (pending != null || passiveResponses != 0))
            connection.abort("响应超时，发送结果待确认");
    };
    private String reconnectAccount = "", reconnectSecret = "";
    private int reconnectAttempt;
    private final Runnable reconnect = this::startConnection;
    private Conversation historyThread;
    private GroupConversation historyGroup;
    private long historyBefore;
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
        chatStore = new ChatStore(this);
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
        if (timelinePane != null && timelinePane.search != null) timelinePane.search.dialog.dismiss();
        screen = next;
        page.removeAllViews();
        page.requestFocus();
        username = password = composer = conversationSearch = null;
        rememberPassword = null;
        primary = secondary = send = null;
        notice = chatNotice = friendRequestSummary = null;
        inbox = messages = null;
        attachmentProgress = null;
        attachmentStatus = null;
        attachmentBar = null;
        inboxScroll = null;
        inboxFilters.clear();
        timelinePane = null;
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
        inboxSummary = ui.text("", 13, MUTED, false);
        ui.add(header, inboxSummary, 5);
        ui.add(header, ui.text("已登录 · " + account, 14, MUTED, false), 2);
        ui.add(page, header, 0);

        LinearLayout tools = ui.row();
        ui.pad(tools, 20, 14, 20, 10);
        tools.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        tools.addView(ui.button("好友", false, v -> showFriendsMenu()));
        tools.addView(ui.button("群组", false, v -> showGroupsMenu()));
        tools.addView(ui.button("＋ 新建私聊", true, v -> newConversation()));
        ui.add(page, tools, 0);

        conversationSearch = ui.input("搜索会话、草稿或待发消息", USER_INPUT);
        conversationSearch.setText(inboxQuery);
        LinearLayout.LayoutParams searchSize = new LinearLayout.LayoutParams(-1, -2);
        searchSize.setMargins(ui.dp(20), ui.dp(2), ui.dp(20), ui.dp(8));
        page.addView(conversationSearch, searchSize);
        conversationSearch.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            public void onTextChanged(CharSequence text, int start, int before, int count) {
                if (screen != Screen.INBOX) return;
                inboxQuery = text.toString();
                refreshFilteredInbox();
            }
            public void afterTextChanged(Editable text) { }
        });

        LinearLayout filters = ui.row();
        ui.pad(filters, 20, 0, 20, 6);
        for (InboxFilter filter : InboxFilter.values()) {
            Button button = ui.button(filter.label, false, v -> {
                if (inboxFilter == filter) return;
                inboxFilter = filter;
                styleInboxFilters();
                refreshFilteredInbox();
            });
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
            if (filter != InboxFilter.ALL) size.setMarginStart(ui.dp(8));
            filters.addView(button, size);
            inboxFilters.put(filter, button);
        }
        styleInboxFilters();
        ui.add(page, filters, 0);

        inboxScroll = new ScrollView(this);
        inbox = ui.column();
        ui.pad(inbox, 20, 0, 20, 18);
        inboxScroll.addView(inbox, new ScrollView.LayoutParams(-1, -2));
        page.addView(inboxScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        addBottomNav(Screen.INBOX);
        refreshInbox();
    }

    private void styleInboxFilters() {
        for (Map.Entry<InboxFilter, Button> entry : inboxFilters.entrySet()) {
            boolean selected = entry.getKey() == inboxFilter;
            Button button = entry.getValue();
            button.setSelected(selected);
            button.setTextColor(selected ? WHITE : FOREST);
            button.setBackground(ui.ripple(selected ? FOREST : MINT, 14, 0));
        }
    }

    private void refreshFilteredInbox() {
        if (inboxScroll == null) return;
        inboxScroll.scrollTo(0, 0);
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
        for (Screen target : new Screen[]{Screen.INBOX, Screen.DISCOVER, Screen.CONTACTS, Screen.ME}) {
            String label = target == Screen.INBOX ? "消息" : target == Screen.CONTACTS ? "通讯录" :
                    target == Screen.DISCOVER ? "聊天室" : "我";
            nav.addView(navItem(label, target, active), new LinearLayout.LayoutParams(0, -2, 1));
        }
        page.addView(nav, new LinearLayout.LayoutParams(-1, -2));
    }

    private void buildContacts() {
        LinearLayout header = ui.column();
        header.setBackgroundColor(PAPER);
        ui.pad(header, 20, 18, 20, 14);
        ui.add(header, ui.text("通讯录", 30, INK, true), 0);
        page.addView(header, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout content = ui.column();
        ui.pad(content, 20, 12, 20, 18);
        ui.add(content, ui.button("新的朋友", false, v -> requestSocial(Request.OPEN_REQUESTS,
                json("op", "friend_requests", "token", token))), 0);
        ui.add(content, ui.button("添加好友", true, v -> promptFriend("发送好友请求", Request.FRIEND_REQUEST)), 8);
        ui.add(content, ui.text("我的好友", 15, MUTED, true), 22);
        if (contacts.isEmpty()) {
            ui.add(content, ui.text("还没有好友会话", 15, INK, true), 8);
            ui.add(content, ui.text("添加好友后，可以在这里快速发起聊天", 14, MUTED, false), 4);
        } else {
            for (String name : contacts) ui.add(content, contactRow(name), 8);
        }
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

    private View contactRow(String name) {
        LinearLayout row = ui.row();
        row.setBackground(ui.ripple(WHITE, 16, LINE));
        row.setElevation(ui.dp(1));
        ui.pad(row, 12, 12, 12, 12);
        row.addView(ui.avatar(name, 44));
        LinearLayout info = ui.column();
        ui.pad(info, 12, 0, 0, 0);
        ui.add(info, ui.text(name, 16, INK, true), 0);
        boolean online = Boolean.TRUE.equals(onlineFriends.get(name));
        ui.add(info, ui.text(online ? "在线" : "离线", 12, online ? ACCENT : MUTED, false), 3);
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        row.setOnClickListener(v -> openChat(thread(name)));
        return row;
    }

    private void buildDiscover() {
        LinearLayout header = ui.column();
        header.setBackgroundColor(PAPER);
        ui.pad(header, 20, 18, 20, 14);
        ui.add(header, ui.text("聊天室", 30, INK, true), 0);
        page.addView(header, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout content = ui.column();
        ui.pad(content, 20, 14, 20, 18);
        ui.add(content, ui.button("创建聊天室", true, v -> promptGroupCreate()), 0);
        ui.add(content, ui.button("刷新聊天室", false, v -> requestSocial(Request.SYNC_ROOMS,
                json("op","groups","token",token))), 8);
        Map<String, ChatStore.InboxState> local = readInboxState();
        for (long id : rooms) {
            InboxEntry entry = groupInboxEntry(groupThread(id), local);
            ui.add(content, groupRow(entry), 10);
        }
        if (rooms.isEmpty()) ui.add(content,ui.text("还没有加入聊天室",14,MUTED,false),18);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        addBottomNav(Screen.DISCOVER);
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
        ui.add(content,ui.button("消息通知设置",false,v -> openNotificationSettings()),0);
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

    private void refreshInbox() {
        inbox.removeAllViews();
        String query = inboxQuery.trim().toLowerCase(java.util.Locale.ROOT);
        ArrayList<InboxEntry> ordered = inboxEntries(readInboxState());
        ordered.sort((left, right) -> {
            int pin = Boolean.compare(pinnedConversations.contains(right.key), pinnedConversations.contains(left.key));
            if (pin != 0) return pin;
            int activity = Long.compare(right.activity, left.activity);
            if (activity != 0) return activity;
            int attention = Boolean.compare(right.needsAttention(), left.needsAttention());
            if (attention != 0) return attention;
            return left.title().compareToIgnoreCase(right.title());
        });
        if (inboxSummary != null) inboxSummary.setText(inboxSummary(ordered));
        int visible = 0;
        for (InboxEntry entry : ordered) {
            if (!inboxFilter.includes(entry)) continue;
            if (!query.isEmpty() && !matchesInbox(entry, query)) continue;
            ui.add(inbox, entry.isGroup() ? groupRow(entry) : conversationRow(entry), 8);
            visible++;
        }
        if (visible == 0) {
            LinearLayout empty = ui.column();
            ui.pad(empty, 18, 20, 18, 20);
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setBackground(ui.rounded(WHITE, 18, LINE));
            String label = ordered.isEmpty() ? InboxFilter.ALL.empty
                    : query.isEmpty() ? inboxFilter.empty : "没有找到匹配的会话";
            ui.add(empty, ui.text(label, 18, INK, true), 0);
            if (ordered.isEmpty()) ui.add(empty, ui.text("开始一段私聊，或打开聊天室", 14, MUTED, false), 7);
            ui.add(inbox, empty, 10);
        }
    }

    private Map<String, ChatStore.InboxState> readInboxState() {
        try {
            return chatStore.inbox(cacheScope());
        } catch (android.database.SQLException ignored) {
            return null;
        }
    }

    private ArrayList<InboxEntry> inboxEntries(Map<String, ChatStore.InboxState> local) {
        ArrayList<InboxEntry> entries = new ArrayList<>();
        for (Conversation thread : conversations.values()) {
            ChatStore.InboxState saved = local == null ? null : local.get(ChatStore.conversation(thread.user, 0));
            InboxEntry entry = new InboxEntry(thread, null, saved, local == null ? thread.draft : "");
            if (pinnedConversations.contains(entry.key) || entry.last() != null || entry.needsAttention()) entries.add(entry);
        }
        for (GroupConversation group : groupConversations.values()) {
            if (accountSync && !rooms.contains(group.id)) continue;
            InboxEntry entry = groupInboxEntry(group, local);
            if (pinnedConversations.contains(entry.key) || entry.last() != null || entry.needsAttention()) entries.add(entry);
        }
        Set<String> cachedKeys = new LinkedHashSet<>(pinnedConversations);
        if (local != null) cachedKeys.addAll(local.keySet());
        for (String key : cachedKeys) {
            if (!key.startsWith("d:")) continue;
            String peer = key.substring(2);
            if (USERNAME.matcher(peer).matches() && !conversations.containsKey(peer)) {
                // Leave recovered rows out of the bounded live conversation map until opened.
                entries.add(new InboxEntry(new Conversation(peer), null, local == null ? null : local.get(key), ""));
            }
        }
        return entries;
    }

    private InboxEntry groupInboxEntry(GroupConversation group, Map<String, ChatStore.InboxState> local) {
        ChatStore.InboxState saved = local == null ? null : local.get(ChatStore.conversation("", group.id));
        return new InboxEntry(null, group, saved, local == null ? group.draft : "");
    }

    private boolean matchesInbox(InboxEntry entry, String query) {
        if (entry.title().toLowerCase(java.util.Locale.ROOT).contains(query)) return true;
        Message last = entry.last();
        if (last != null && last.summaryText().toLowerCase(java.util.Locale.ROOT).contains(query)) return true;
        if (entry.draft.toLowerCase(java.util.Locale.ROOT).contains(query)) return true;
        for (ChatStore.Outgoing item : entry.queued)
            if (item.text.toLowerCase(java.util.Locale.ROOT).contains(query)) return true;
        return false;
    }

    private String inboxSummary(ArrayList<InboxEntry> entries) {
        int unread = 0, pending = 0, unconfirmed = 0, failed = 0, drafts = 0;
        for (InboxEntry entry : entries) {
            unread += entry.unread();
            for (ChatStore.Outgoing item : entry.queued) {
                if (item.failed) ++failed;
                else if (item.attempted) ++unconfirmed;
                else ++pending;
            }
            if (entry.hasDraft()) ++drafts;
        }
        StringBuilder summary = new StringBuilder();
        if (unread > 0) summary.append(unread).append(" 条未读");
        if (pending > 0) appendSummary(summary,pending + " 条待发送");
        if (unconfirmed > 0) appendSummary(summary,unconfirmed + " 条待确认");
        if (failed > 0) appendSummary(summary,failed + " 条发送失败");
        if (drafts > 0) appendSummary(summary,drafts + " 个草稿");
        return summary.length() == 0 ? "所有消息都已读" : summary.toString();
    }

    private static void appendSummary(StringBuilder summary, String value) {
        if (summary.length() > 0) summary.append(" · ");
        summary.append(value);
    }

    private String entrySummary(InboxEntry entry) {
        if (entry.failed()) return reliableSend ? "发送失败 · 进入会话重试" : "发送失败 · 当前服务端不支持重试";
        if (entry.hasDraft()) return "草稿：" + entry.draft;
        if (entry.pending()) {
            if (!reliableSend) return "已保留 · 当前服务端不支持发送待发消息";
            for (ChatStore.Outgoing item : entry.queued)
                if (isSending(item)) return "发送中…";
            for (ChatStore.Outgoing item : entry.queued)
                if (item.attempted) return "结果待确认 · 将用原消息重试";
            return "待发送 · 网络恢复后自动发送";
        }
        Message last = entry.last();
        if (last == null) return entry.isGroup() ? "暂无群消息" : "暂无消息";
        return last.summaryText();
    }

    private int entrySummaryColor(InboxEntry entry) {
        return entry.failed() ? ERROR : entry.pending() || entry.hasDraft() ? ACCENT : MUTED;
    }

    private View conversationRow(InboxEntry entry) {
        Conversation thread = entry.conversation;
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
        ui.add(info, preview(entrySummary(entry), 14, entrySummaryColor(entry), entry.needsAttention()), 2);
        LinearLayout end = ui.column();
        end.setGravity(Gravity.END);
        addConversationLabels(end, entry.key);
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
        row.setOnClickListener(v -> openChat(thread(thread.user)));
        row.setOnLongClickListener(v -> showConversationMenu(entry));
        return row;
    }

    private View groupRow(InboxEntry entry) {
        GroupConversation group = entry.group;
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
        ui.add(info, preview(entrySummary(entry), 14, entrySummaryColor(entry), entry.needsAttention()), 2);
        LinearLayout end = ui.column();
        end.setGravity(Gravity.END);
        addConversationLabels(end, entry.key);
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
        row.setOnLongClickListener(v -> showConversationMenu(entry));
        return row;
    }

    private void addConversationLabels(LinearLayout end, String key) {
        if (pinnedConversations.contains(key)) end.addView(ui.text("置顶", 12, ACCENT, true));
        if (mutedConversations.contains(key)) end.addView(ui.text("免打扰", 12, MUTED, false));
    }

    private boolean showConversationMenu(InboxEntry entry) {
        String scope = cacheScope();
        String key = entry.key;
        String[] actions = {
            pinnedConversations.contains(key) ? "取消置顶" : "置顶会话",
            mutedConversations.contains(key) ? "取消免打扰" : "消息免打扰"
        };
        showDialog(new AlertDialog.Builder(this).setTitle(entry.title())
                .setItems(actions, (dialog, which) -> {
                    if (!scope.equals(cacheScope()) ||
                            (entry.isGroup() && accountSync && !rooms.contains(entry.group.id))) return;
                    boolean pin = which == 0;
                    Set<String> flags = pin ? pinnedConversations : mutedConversations;
                    boolean enable = !flags.contains(key);
                    try {
                        if (pin) chatStore.pin(scope, key, enable);
                        else chatStore.mute(scope, key, enable);
                        if (enable) flags.add(key);
                        else flags.remove(key);
                        if (!pin && enable) dismissChatNotification(key);
                        if (screen == Screen.INBOX) {
                            if (pin) refreshFilteredInbox();
                            else refreshInbox();
                        } else if (screen == Screen.DISCOVER) show(Screen.DISCOVER);
                    } catch (android.database.SQLException e) {
                        Toast.makeText(this,"无法保存会话设置",Toast.LENGTH_SHORT).show();
                    }
                }).create());
        return true;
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
                    else finishSession("已断开");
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
                writeRequest(json("op", "change_password", "token", token,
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
        if (request == Request.GROUP_SEND && reliableSend) {
            queueMessage("",payload.optLong("group_id"),payload.optString("text"),false);
            return;
        }
        try {
            writeRequest(payload);
            pending = request;
            if (request == Request.HISTORY_CHAT) historyThread = selected;
            if (request == Request.HISTORY_GROUP) historyGroup = selectedGroup;
            if (historyThread != null || historyGroup != null) historyBefore = payload.optLong("before_id");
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
                if (accountSync) requestSocial(Request.SYNC_ROOMS, json("op","groups","token",token));
                else if (!sendOutbox()) {
                    writeRequest(json("op", "ping", "token", token));
                    pending = Request.PING;
                }
            } catch (IllegalArgumentException | IllegalStateException ignored) {
                // The connection callback reports the actual disconnect reason.
            }
        }
        if (connection != null) heartbeatHandler.postDelayed(heartbeat, 60_000L);
    }

    private void completeSocial(Request request, JSONObject frame) {
        String status = frame.optString("status");
        if (request == Request.GROUP_INFO) {
            if ("ok".equals(status)) showGroupInfo(frame);
            else Toast.makeText(this,statusText(status),Toast.LENGTH_LONG).show();
            return;
        }
        if (request == Request.GROUP_RENAME && "ok".equals(status)) requestRoomRefresh();
        if (request == Request.RETRACT) {
            if (!"ok".equals(status)) Toast.makeText(this,statusText(status),Toast.LENGTH_LONG).show();
            return;
        }
        if (request == Request.FRIENDS) {
            JSONArray values = frame.optJSONArray("friends");
            if (screen == Screen.CONTACTS) {
                if (!"ok".equals(status) || values == null) return;
                contacts.clear();
                for (int i = 0; values != null && i < values.length(); ++i) {
                    String name = values.optString(i);
                    if (USERNAME.matcher(name).matches()) contacts.add(name);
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
        if (request == Request.OPEN_REQUESTS) {
            if ("ok".equals(status)) showFriendRequests(frame.optJSONArray("requests"));
            else Toast.makeText(this,statusText(status),Toast.LENGTH_LONG).show();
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
            Conversation targetThread = historyThread;
            GroupConversation targetGroup = historyGroup;
            boolean older = historyBefore > 0;
            historyThread = null;
            historyGroup = null;
            JSONArray history = frame.optJSONArray("messages");
            if ("ok".equals(status) && history != null) {
                if (request == Request.HISTORY_CHAT && targetThread != null) {
                    ArrayDeque<Message> merged = new ArrayDeque<>();
                    for (int i = 0; i < history.length(); ++i) {
                        JSONObject item = history.optJSONObject(i);
                        if (item == null || hiddenMessages.contains(item.optLong("id"))) continue;
                        String from = item.optString("from");
                        Message message = new Message(item.optString("text"),
                                account.equals(from), item.optLong("time"), item.optLong("id"));
                        message.retracted = item.optBoolean("retracted");
                        readAttachment(message,item);
                        merged.addLast(message);
                    }
                    mergeHistory(targetThread.messages, merged);
                    targetThread.deliveredThrough = Math.max(targetThread.deliveredThrough,frame.optLong("received_through"));
                    targetThread.readThrough = Math.max(targetThread.readThrough,frame.optLong("read_through"));
                    targetThread.localReadThrough = Math.max(targetThread.localReadThrough,frame.optLong("local_read_through"));
                    updateReceiptLabels(targetThread);
                    targetThread.historyLoaded = true;
                    targetThread.hasOlder = historyPaging && frame.optBoolean("has_more");
                    if (screen == Screen.CHAT && selected == targetThread) {
                        refreshMessages(!older);
                        timelinePane.post(this::sendVisibleReceipt);
                    }
                } else if (request == Request.HISTORY_GROUP && targetGroup != null) {
                    ArrayDeque<Message> merged = new ArrayDeque<>();
                    for (int i = 0; i < history.length(); ++i) {
                        JSONObject item = history.optJSONObject(i);
                        if (item == null || hiddenMessages.contains(item.optLong("id"))) continue;
                        String from = item.optString("from");
                        Message message = Message.group(item.optString("text"), from, account.equals(from),
                            item.optBoolean("retracted"), item.optLong("time"), item.optLong("id"));
                        readAttachment(message,item);
                        merged.addLast(message);
                    }
                    mergeHistory(targetGroup.messages, merged);
                    targetGroup.historyLoaded = true;
                    targetGroup.hasOlder = historyPaging && frame.optBoolean("has_more");
                    if (screen == Screen.GROUP_CHAT && selectedGroup == targetGroup) refreshGroupMessages(!older);
                }
            } else if (!"ok".equals(status)) {
                Toast.makeText(this, statusText(status), Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (request == Request.SYNC_ROOMS) {
            JSONArray values = frame.optJSONArray("groups");
            if ("ok".equals(status) && values != null) {
                rooms.clear();
                roomStarts.clear();
                JSONArray starts = frame.optJSONArray("room_starts");
                for (int i = 0; starts != null && i < starts.length(); ++i) {
                    JSONObject start = starts.optJSONObject(i);
                    if (start != null) roomStarts.put(start.optLong("group_id"),start.optLong("after_id"));
                }
                for (int i = 0; i < values.length(); ++i) {
                    String value = values.optString(i);
                    int split = value.indexOf(':');
                    if (split <= 0) continue;
                    try {
                        long id = Long.parseLong(value.substring(0, split));
                        rooms.add(id);
                        groupThread(id, value.substring(split + 1));
                    } catch (NumberFormatException ignored) { }
                }
                groupConversations.keySet().retainAll(rooms);
                for (GroupConversation room : groupConversations.values()) {
                    Long start = roomStarts.get(room.id);
                    if (start != null) room.messages.removeIf(message -> message.id <= start);
                }
                if (restoreCache) {
                    restoreCache = false;
                    try {
                        long cursor = chatStore.cursor(cacheScope());
                        for (JSONObject event : chatStore.recent(cacheScope())) {
                            applyMessageEvent(event,true);
                            if (event.optLong("id") <= cursor) recordSyncedIncoming(event);
                        }
                    } catch (android.database.SQLException | IllegalStateException e) {
                        Toast.makeText(this,"无法读取本机聊天缓存",Toast.LENGTH_SHORT).show();
                    }
                }
                if (selectedGroup != null && !rooms.contains(selectedGroup.id)) {
                    selectedGroup = null;
                    show(Screen.DISCOVER);
                } else if (screen == Screen.DISCOVER) show(Screen.DISCOVER);
                else if (screen == Screen.INBOX) refreshInbox();
                openNotification();
                if (receipts) requestReceipts("");
                else if (accountSync) requestSync();
            }
            return;
        }
        if (request == Request.GROUPS) {
            JSONArray groups = frame.optJSONArray("groups");
            if (screen == Screen.CONTACTS || screen == Screen.DISCOVER) {
                for (int i = 0; groups != null && i < groups.length(); ++i) {
                    String value = groups.optString(i);
                    int separator = value.indexOf(':');
                    if (separator <= 0) continue;
                    try {
                        long id = Long.parseLong(value.substring(0, separator));
                        rooms.add(id);
                        groupThread(id, value.substring(separator + 1));
                    } catch (NumberFormatException ignored) { }
                }
                contactsLoaded = screen == Screen.CONTACTS;
                if (screen == Screen.DISCOVER) {
                    if (!rooms.isEmpty()) show(Screen.DISCOVER);
                } else show(Screen.CONTACTS);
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
        if (request == Request.GROUP_CREATE && "ok".equals(status)) {
            message = "群组已创建，编号：" + frame.optLong("group_id");
            requestRoomRefresh();
        }
        if (request == Request.GROUP_SEND
                && ("queued".equals(status) || "offline".equals(status))) {
            completeGroupSend(frame.optLong("message_id"),frame.optLong("time"));
            message = "offline".equals(status) ? "已保存，暂无其他群成员" : "群消息已发送";
        } else if (request == Request.GROUP_SEND && pendingGroup != null) {
            pendingGroup.error = message;
            pendingGroup = null;
            pendingText = "";
            if (screen == Screen.GROUP_CHAT) renderGroupComposer();
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private static void mergeHistory(ArrayDeque<Message> timeline, ArrayDeque<Message> history) {
        java.util.Set<Long> known = new java.util.HashSet<>();
        for (Message message : history) if (message.id > 0) known.add(message.id);
        for (Message message : timeline)
            if (message.id == 0 || known.add(message.id)) history.addLast(message);
        ArrayList<Message> ordered = new ArrayList<>(history);
        ordered.sort(Comparator.comparingLong(message -> message.id > 0 ? message.id : Long.MAX_VALUE));
        timeline.clear();
        timeline.addAll(ordered);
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
            if (timelinePane != null && timelinePane.search != null && timelinePane.search.dialog == dialog) {
                timelinePane.search = null;
            }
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
        dismissChatNotification(ChatStore.conversation(thread.user, 0));
        show(Screen.CHAT);
        if (!thread.historyLoaded || receipts) requestHistory(0);
        else sendVisibleReceipt();
    }

    private void openGroup(long id, String name) {
        selectedGroup = groupConversations.get(id);
        if (selectedGroup == null) {
            selectedGroup = new GroupConversation(id, name);
            groupConversations.put(id, selectedGroup);
        }
        selectedGroup.unread = 0;
        dismissChatNotification(ChatStore.conversation("", id));
        show(Screen.GROUP_CHAT);
        if (!selectedGroup.historyLoaded) requestHistory(0);
    }

    private void requestHistory(long before) {
        try {
            boolean group = screen == Screen.GROUP_CHAT && selectedGroup != null;
            if (!group && (screen != Screen.CHAT || selected == null)) return;
            JSONObject history = json("op","history","token",token);
            if (group) history.put("group_id",selectedGroup.id);
            else history.put("peer",selected.user);
            if (before > 0) history.put("before_id",before);
            requestSocial(group ? Request.HISTORY_GROUP : Request.HISTORY_CHAT,history);
        } catch (JSONException e) {
            Toast.makeText(this,"历史记录请求格式错误",Toast.LENGTH_LONG).show();
        }
    }

    private void requestGroupInfo(long id, String after) {
        try {
            JSONObject request = json("op","group_info","token",token,"after_member",after);
            request.put("group_id",id);
            requestSocial(Request.GROUP_INFO,request);
        } catch (JSONException e) {
            Toast.makeText(this,"无法请求聊天室详情",Toast.LENGTH_SHORT).show();
        }
    }

    private void showGroupInfo(JSONObject frame) {
        long id = frame.optLong("group_id");
        JSONArray members = frame.optJSONArray("members");
        if (id <= 0 || members == null || screen != Screen.GROUP_CHAT ||
                selectedGroup == null || selectedGroup.id != id) return;
        String owner = frame.optString("owner");
        String[] names = new String[members.length()];
        for (int i = 0; i < names.length; ++i) names[i] = members.optString(i);
        AlertDialog.Builder details = new AlertDialog.Builder(this)
                .setTitle(frame.optString("name") + " · " + frame.optLong("member_count") + " 人")
                .setItems(names,(dialog,which) -> {
                    if (!account.equals(owner) || names[which].equals(owner)) return;
                    changeRoomMember(id,names[which],false);
                }).setNegativeButton("关闭",null);
        if (frame.optBoolean("has_more") && names.length > 0)
            details.setNeutralButton("下一页",(dialog,which) -> requestGroupInfo(id,names[names.length-1]));
        if (account.equals(owner)) details.setPositiveButton("管理",(dialog,which) -> {
            showDialog(new AlertDialog.Builder(this).setTitle("管理聊天室")
                    .setItems(new String[]{"添加成员","修改名称"},(menu,choice) -> {
                        if (choice == 0) promptGroupMember(Request.GROUP_ADD,id);
                        else renameRoom(id);
                    }).create());
        });
        showDialog(details.create());
    }

    private void changeRoomMember(long id, String member, boolean add) {
        showDialog(new AlertDialog.Builder(this).setTitle((add ? "添加 " : "移除 ") + member)
                .setNegativeButton("取消",null).setPositiveButton("确认",(dialog,which) -> {
                    try {
                        JSONObject request = json("op",add ? "group_add" : "group_remove","token",token,"user",member);
                        request.put("group_id",id);
                        requestSocial(add ? Request.GROUP_ADD : Request.GROUP_REMOVE,request);
                    } catch (JSONException e) {
                        Toast.makeText(this,"无法提交成员变更",Toast.LENGTH_SHORT).show();
                    }
                }).create());
    }

    private void renameRoom(long id) {
        EditText input = ui.input("新名称",InputType.TYPE_CLASS_TEXT);
        showDialog(new AlertDialog.Builder(this).setTitle("修改聊天室名称").setView(input)
                .setNegativeButton("取消",null).setPositiveButton("保存",(dialog,which) -> {
                    try {
                        JSONObject request = json("op","group_rename","token",token,"name",value(input).trim());
                        request.put("group_id",id);
                        requestSocial(Request.GROUP_RENAME,request);
                    } catch (JSONException e) {
                        Toast.makeText(this,"无法提交聊天室名称",Toast.LENGTH_SHORT).show();
                    }
                }).create());
    }

    private void historyControl(ArrayDeque<Message> timeline, boolean loaded, boolean more) {
        if (!loaded) ui.add(messages,ui.button("加载历史",false,v -> requestHistory(0)),4);
        else if (more) {
            for (Message message : timeline) {
                if (message.id > 0) {
                    ui.add(messages,ui.button("加载更早消息",false,v -> requestHistory(message.id)),4);
                    break;
                }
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
        header.addView(ui.button("搜索", false, v -> searchTimeline()));
        if (roomDetails) header.addView(ui.button("详情",false,v -> requestGroupInfo(selectedGroup.id,"")));
        identity.setOnLongClickListener(v -> {
            searchTimeline();
            return true;
        });
        ui.add(page, header, 0);
        divider();

        addTimelinePane();
        divider();

        LinearLayout footer = ui.column();
        footer.setBackgroundColor(SURFACE);
        footer.setElevation(ui.dp(4));
        ui.pad(footer, 12, 8, 12, 10);
        chatNotice = feedback();
        ui.add(footer, chatNotice, 0);
        addAttachmentProgress(footer);
        LinearLayout actions = ui.row();
        composer = ui.input("输入群消息", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        composer.setSingleLine(false);
        composer.setMaxLines(4);
        bindDraft("",selectedGroup.id,selectedGroup.draft);
        actions.addView(composer, new LinearLayout.LayoutParams(0, -2, 1));
        if (attachments) actions.addView(attachmentButton("",selectedGroup.id));
        send = ui.button("发送", true, v -> sendGroupMessage());
        LinearLayout.LayoutParams sendSize = new LinearLayout.LayoutParams(-2, -2);
        sendSize.leftMargin = ui.dp(8);
        actions.addView(send, sendSize);
        ui.add(footer, actions, 4);
        ui.add(page, footer, 0);
        renderGroupComposer();
        refreshGroupMessages(true);
    }

    private void refreshGroupMessages(boolean followIfNear) {
        timelinePane.beforeRefresh(followIfNear);
        messages.removeAllViews();
        historyControl(selectedGroup.messages,selectedGroup.historyLoaded,selectedGroup.hasOlder);
        if (selectedGroup.messages.isEmpty()) {
            TextView empty = ui.text("还没有群消息", 14, MUTED, false);
            empty.setGravity(Gravity.CENTER);
            ui.add(messages, empty, 16);
        }
        for (Message message : selectedGroup.messages) {
            LinearLayout line = ui.row();
            line.setTag(message.timelineKey());
            line.setGravity(message.outgoing ? Gravity.END : Gravity.START);
            LinearLayout bubble = ui.column();
            bubble.setBackground(ui.rounded(message.outgoing ? MINT : WHITE, 17, message.outgoing ? 0 : LINE));
            bubble.setElevation(ui.dp(1));
            ui.pad(bubble, 13, 8, 13, 8);
            if (!message.outgoing && !message.retracted && !message.sender.isEmpty())
                ui.add(bubble, preview(message.sender, 12, ACCENT, true), 0);
            ui.add(bubble, messageContent(message), 0);
            ui.add(bubble, ui.text(time(message), 11, MUTED, false), 2);
            line.addView(bubble, new LinearLayout.LayoutParams(-2, -2));
            ui.add(messages, line, 8);
        }
        showOutbox("",selectedGroup.id);
        timelinePane.refreshSearch();
    }

    private void renderGroupComposer() {
        boolean sending = pendingGroup == selectedGroup;
        composer.setEnabled(!sending);
        ui.enabled(send, reliableSend || pending == null);
        String message = sending ? "发送中…" : recoveringSession ? "连接中断，消息保留在本机" : selectedGroup.error;
        feedback(chatNotice, message, !sending && !message.isEmpty());
    }

    private void sendGroupMessage() {
        if (!reliableSend && (connection == null || pending != null)) return;
        String text = value(composer);
        if (text.isEmpty() || byteLength(text) > 4096) {
            selectedGroup.error = "消息正文须为 1–4096 个 UTF-8 字节";
            renderGroupComposer();
            return;
        }
        if (reliableSend) {
            if (queueMessage("",selectedGroup.id,text,true)) composer.setText("");
            return;
        }
        try {
            JSONObject request = json("op", "group_send", "token", token, "text", text);
            request.put("group_id", selectedGroup.id);
            writeRequest(request);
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

    private void completeGroupSend(long messageId, long seconds) {
        if (pendingGroup == null) return;
        pendingGroup.messages.addLast(new Message(pendingText, true, seconds, messageId));
        if (trimHistory(pendingGroup.messages) && historyPaging) pendingGroup.hasOlder = true;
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
        header.addView(ui.button("搜索", false, v -> searchTimeline()));
        identity.setOnLongClickListener(v -> {
            searchTimeline();
            return true;
        });
        boolean online = Boolean.TRUE.equals(onlineFriends.get(selected.user));
        ui.add(identity, ui.text(online ? "在线" : "离线", 12, online ? ACCENT : MUTED, false), 3);
        ui.add(identity, ui.text("在线私聊", 12, MUTED, false), 0);
        ui.add(page, header, 0);
        divider();

        addTimelinePane();
        divider();

        LinearLayout footer = ui.column();
        footer.setBackgroundColor(SURFACE);
        footer.setElevation(ui.dp(4));
        ui.pad(footer, 12, 8, 12, 10);
        chatNotice = feedback();
        ui.add(footer, chatNotice, 0);
        addAttachmentProgress(footer);
        LinearLayout actions = ui.row();
        actions.setGravity(Gravity.BOTTOM);
        composer = ui.input("输入消息", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        composer.setSingleLine(false);
        composer.setMaxLines(4);
        bindDraft(selected.user,0,selected.draft);
        composer.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        composer.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            public void onTextChanged(CharSequence text, int start, int before, int count) {
                sendTyping(text.length() > 0);
            }
            public void afterTextChanged(Editable text) { }
        });
        actions.addView(composer, new LinearLayout.LayoutParams(0, -2, 1));
        if (attachments) actions.addView(attachmentButton(selected.user,0));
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
        ui.enabled(send, reliableSend || pending == null);
        String message = sendingHere ? "发送中…" : recoveringSession ? "连接中断，消息保留在本机" : selected.error;
        feedback(chatNotice, message, !sendingHere && !message.isEmpty());
    }

    private void refreshMessages(boolean followIfNear) {
        timelinePane.beforeRefresh(followIfNear);
        messages.removeAllViews();
        historyControl(selected.messages,selected.historyLoaded,selected.hasOlder);
        if (selected.messages.isEmpty()) {
            TextView empty = ui.text("此会话暂无消息", 14, MUTED, false);
            empty.setGravity(Gravity.CENTER);
            ui.add(messages, empty, 16);
        }
        for (Message message : selected.messages) {
            LinearLayout line = ui.row();
            line.setTag(message.timelineKey());
            line.setGravity(message.outgoing ? Gravity.END : Gravity.START);
            LinearLayout bubble = ui.column();
            bubble.setBackground(ui.rounded(message.outgoing ? MINT : WHITE, 17, message.outgoing ? 0 : LINE));
            bubble.setElevation(ui.dp(1));
            ui.pad(bubble, 13, 8, 13, 8);
            ui.add(bubble, messageContent(message), 0);
            String meta = message.outgoing ? (message.read ? "已读 · " :
                    message.delivered ? "已送达 · " : "已发送 · ") + time(message)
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
        showOutbox(selected.user,0);
        timelinePane.refreshSearch();
    }

    private View messageContent(Message message) {
        int available = getResources().getConfiguration().screenWidthDp;
        int maxWidth = ui.dp(Math.max(120, Math.min(400, available - 110)));
        View.OnLongClickListener actions = v -> { messageActions(message); return true; };
        if (message.retracted || message.attachmentName == null) {
            TextView body = ui.text(message.text, 16, INK, false);
            body.setMaxWidth(maxWidth);
            body.setOnLongClickListener(actions);
            return body;
        }

        LinearLayout content = ui.column();
        String name = message.attachmentName.isEmpty() ? "附件" : message.attachmentName;
        String size = message.attachmentSize > 0
                ? Formatter.formatShortFileSize(this, message.attachmentSize) : "大小未知";
        boolean saveable = canSaveAttachment(message);
        LinearLayout card = ui.column();
        card.setMinimumHeight(ui.dp(48));
        card.setOnLongClickListener(actions);
        TextView title = ui.text(name, 16, INK, true);
        title.setMaxWidth(maxWidth);
        ui.add(card, title, 0);
        TextView detail = ui.text(saveable ? size + " · 点按保存" : size, 12, MUTED, false);
        detail.setMaxWidth(maxWidth);
        ui.add(card, detail, 3);
        if (saveable) {
            card.setFocusable(true);
            card.setContentDescription("保存附件：" + name + "，" + size);
            title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            detail.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            card.setOnClickListener(v -> startAttachmentDownload(message));
        }
        ui.add(content, card, 0);
        if (!message.text.isEmpty() && !message.text.equals(name) && !message.text.equals("附件：" + name)) {
            TextView caption = ui.text(message.text, 15, INK, false);
            caption.setMaxWidth(maxWidth);
            caption.setOnLongClickListener(actions);
            ui.add(content, caption, 4);
        }
        return content;
    }

    private void addTimelinePane() {
        timelinePane = new TimelinePane();
        messages = timelinePane.body;
        page.addView(timelinePane, new LinearLayout.LayoutParams(-1, 0, 1));
    }

    private final class TimelinePane extends FrameLayout {
        final ScrollView scroll = new ScrollView(ChatActivity.this);
        final LinearLayout body = ui.column();
        final Button latest;
        final int threshold = ui.dp(56);
        boolean refreshing, follow;
        Object anchor, highlightedMessage, pendingJump;
        int anchorOffset, previousY;
        TimelineSearch search;

        TimelinePane() {
            super(ChatActivity.this);
            ui.pad(body, 16, 14, 16, 16);
            scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
            addView(scroll, new FrameLayout.LayoutParams(-1, -1));
            latest = ui.button("↓ 回到最新", false, button -> {
                clearHighlight();
                follow = true;
                scroll.scrollTo(0, body.getHeight());
                post(ChatActivity.this::sendVisibleReceipt);
            });
            latest.setVisibility(View.INVISIBLE);
            FrameLayout.LayoutParams position = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
            position.setMarginEnd(ui.dp(12));
            position.bottomMargin = ui.dp(8);
            addView(latest, position);
            scroll.setOnScrollChangeListener((view, x, y, oldX, oldY) -> updateLatest());
        }

        private boolean nearBottom() {
            return body.getHeight() - scroll.getHeight() - scroll.getScrollY() <= threshold;
        }

        boolean followingLatest() {
            return highlightedMessage == null && nearBottom();
        }

        boolean showingNewest() {
            return !refreshing && highlightedMessage == null && !scroll.canScrollVertically(1);
        }

        void refreshSearch() {
            if (search != null) search.update();
        }

        void jumpTo(Object key) {
            if (body.findViewWithTag(key) == null) return;
            clearHighlight();
            highlightedMessage = pendingJump = key;
            requestLayout();
        }

        private void clearHighlight() {
            if (highlightedMessage != null) {
                View row = body.findViewWithTag(highlightedMessage);
                if (row != null) row.setBackground(null);
            }
            highlightedMessage = pendingJump = null;
        }

        void beforeRefresh(boolean followIfNear) {
            if (refreshing) return;
            refreshing = true;
            follow = followIfNear && followingLatest();
            previousY = scroll.getScrollY();
            anchor = null;
            if (follow) return;
            for (int index = 0; index < body.getChildCount(); index++) {
                View row = body.getChildAt(index);
                if (row.getTag() != null && row.getBottom() > previousY) {
                    anchor = row.getTag();
                    anchorOffset = row.getTop() - previousY;
                    break;
                }
            }
        }

        @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            boolean followResize = !refreshing && scroll.getHeight() != bottom - top && followingLatest();
            super.onLayout(changed, left, top, right, bottom);
            if (pendingJump != null) {
                View row = body.findViewWithTag(pendingJump);
                if (row != null) scroll.scrollTo(0, row.getTop() - ui.dp(8));
                pendingJump = null;
            } else if (followResize || (refreshing && follow)) {
                scroll.scrollTo(0, body.getHeight());
            } else if (refreshing) {
                View row = anchor == null ? null : body.findViewWithTag(anchor);
                scroll.scrollTo(0, row == null ? previousY : row.getTop() - anchorOffset);
            }
            refreshing = false;
            anchor = null;
            if (highlightedMessage != null) {
                View row = body.findViewWithTag(highlightedMessage);
                if (row == null) highlightedMessage = null;
                else if (row.getBackground() == null) row.setBackground(ui.rounded(LIME, 17, ACCENT));
            }
            updateLatest();
        }

        private void updateLatest() {
            boolean showLatest = highlightedMessage != null || !nearBottom();
            latest.setVisibility(showLatest ? View.VISIBLE : View.INVISIBLE);
        }
    }

    private String time(Message message) {
        return android.text.format.DateFormat.getTimeFormat(this).format(message.time);
    }

    private void searchTimeline() {
        if (timelinePane == null) return;
        TimelineSearch search = screen == Screen.CHAT
                ? new TimelineSearch(timelinePane, selected.messages, selected.user)
                : new TimelineSearch(timelinePane, selectedGroup.messages, "");
        timelinePane.search = search;
        showDialog(search.dialog);
    }

    private final class TimelineSearch {
        final TimelinePane pane;
        final ArrayDeque<Message> timeline;
        final String peer;
        final AlertDialog dialog;
        final EditText input = ui.input("搜索已加载消息", InputType.TYPE_CLASS_TEXT);
        final TextView status = ui.text("", 14, MUTED, false);
        final ArrayAdapter<CharSequence> results =
                new ArrayAdapter<>(ChatActivity.this, android.R.layout.simple_list_item_1);
        final ArrayList<Object> keys = new ArrayList<>();

        TimelineSearch(TimelinePane pane, ArrayDeque<Message> timeline, String peer) {
            this.pane = pane;
            this.timeline = timeline;
            this.peer = peer;
            LinearLayout content = ui.column();
            ui.pad(content, 20, 12, 20, 8);
            ui.add(content, input, 0);
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            ui.add(content, status, 10);
            ListView list = new ListView(ChatActivity.this);
            list.setAdapter(results);
            content.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
            dialog = new AlertDialog.Builder(ChatActivity.this).setTitle("搜索本会话")
                    .setView(content).setNegativeButton("关闭", null).create();
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
            input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
            input.setOnEditorActionListener((view, action, event) -> {
                if (action != EditorInfo.IME_ACTION_SEARCH) return false;
                getSystemService(InputMethodManager.class).hideSoftInputFromWindow(input.getWindowToken(), 0);
                return true;
            });
            list.setOnItemClickListener((parent, row, position, id) -> {
                Object key = keys.get(position);
                dialog.dismiss();
                if (timelinePane == pane) pane.jumpTo(key);
            });
            input.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
                public void onTextChanged(CharSequence text, int start, int before, int count) { update(); }
                public void afterTextChanged(Editable text) { }
            });
            input.requestFocus();
            update();
        }

        void update() {
            keys.clear();
            results.setNotifyOnChange(false);
            results.clear();
            String query = value(input).trim();
            if (query.isEmpty()) {
                status.setText("输入关键词，只搜索本会话已加载的消息。");
            } else {
                Pattern term = Pattern.compile(query,
                        Pattern.LITERAL | Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
                for (Iterator<Message> it = timeline.descendingIterator(); it.hasNext(); ) {
                    Message message = it.next();
                    if (message.retracted) continue;
                    String sender = message.outgoing ? "你" : peer.isEmpty() ? message.sender : peer;
                    String text = sender.isEmpty() ? message.text : sender + "：" + message.text;
                    Matcher match = term.matcher(text);
                    if (!match.find()) continue;
                    keys.add(message.timelineKey());
                    results.add(resultPreview(message, text, match.start(), match.end()));
                }
                status.setText(keys.isEmpty() ? "已加载的消息中没有匹配项"
                        : keys.size() + " 条匹配 · 点按定位");
            }
            results.notifyDataSetChanged();
        }

        private CharSequence resultPreview(Message message, String text, int start, int end) {
            int before = Math.min(24, text.codePointCount(0, start));
            int excerptStart = text.offsetByCodePoints(start, -before);
            int excerptEnd = text.offsetByCodePoints(excerptStart,
                    Math.min(96, text.codePointCount(excerptStart, text.length())));
            String timestamp = DateUtils.formatDateTime(ChatActivity.this, message.time.getTime(),
                    DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_TIME);
            SpannableStringBuilder label = new SpannableStringBuilder(timestamp).append('\n');
            if (excerptStart > 0) label.append("…");
            int offset = label.length() - excerptStart;
            label.append(text.substring(excerptStart, excerptEnd).replace('\n', ' ').replace('\r', ' '));
            label.setSpan(new ForegroundColorSpan(ACCENT), offset + start, offset + Math.min(end, excerptEnd),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (excerptEnd < text.length()) label.append("…");
            return label;
        }
    }

    private void messageActions(Message message) {
        ArrayList<String> options = new ArrayList<>();
        if (!message.retracted) {
            options.add("复制");
            options.add("引用到输入框");
            if (reliableSend && message.attachmentName == null) options.add("转发给用户");
            if (canSaveAttachment(message)) options.add("保存附件");
            if (canRetract && message.outgoing && message.id > 0) options.add("为所有人撤回");
        }
        if (message.id > 0) options.add("仅本机删除");
        options.add("搜索本会话");
        String[] actions = options.toArray(new String[0]);
        showDialog(new AlertDialog.Builder(this).setTitle("消息操作").setItems(actions,(dialog,which) -> {
            if ("复制".equals(actions[which])) {
                getSystemService(android.content.ClipboardManager.class)
                        .setPrimaryClip(android.content.ClipData.newPlainText("消息",message.text));
            } else if ("引用到输入框".equals(actions[which])) {
                String quote = "> " + message.text.replace("\n","\n> ") + "\n";
                if (byteLength(quote + value(composer)) <= 4096) {
                    composer.getText().insert(0,quote);
                    composer.setSelection(composer.length());
                } else Toast.makeText(this,"引用过长，请先复制所需片段",Toast.LENGTH_SHORT).show();
            } else if ("转发给用户".equals(actions[which])) {
                EditText target = ui.input("接收者账号",InputType.TYPE_CLASS_TEXT);
                showDialog(new AlertDialog.Builder(this).setTitle("转发这条消息")
                        .setView(target).setNegativeButton("取消",null).setPositiveButton("转发",(confirm,index) -> {
                            String peer = value(target).trim();
                            if (USERNAME.matcher(peer).matches()) queueMessage(peer,0,message.text,false);
                            else Toast.makeText(this,"请输入有效的接收者账号",Toast.LENGTH_SHORT).show();
                        }).create());
            } else if ("保存附件".equals(actions[which])) {
                startAttachmentDownload(message);
            } else if ("仅本机删除".equals(actions[which])) {
                try {
                    chatStore.hide(cacheScope(),message.id);
                    hiddenMessages.add(message.id);
                    if (screen == Screen.CHAT) selected.messages.remove(message);
                    if (screen == Screen.GROUP_CHAT) selectedGroup.messages.remove(message);
                    refreshActiveTimeline();
                } catch (android.database.SQLException e) {
                    Toast.makeText(this,"无法在本机删除消息",Toast.LENGTH_SHORT).show();
                }
            } else if ("为所有人撤回".equals(actions[which])) {
                showDialog(new AlertDialog.Builder(this).setTitle("为所有人撤回这条消息？")
                        .setNegativeButton("取消",null).setPositiveButton("撤回",(confirm,index) -> {
                            try {
                                JSONObject request = json("op","retract","token",token);
                                request.put("message_id",message.id);
                                requestSocial(Request.RETRACT,request);
                            } catch (JSONException e) {
                                Toast.makeText(this,"无法提交撤回",Toast.LENGTH_SHORT).show();
                            }
                        }).create());
            } else searchTimeline();
        }).create());
    }

    private void addMessage(Conversation thread, Message message) {
        thread.messages.addLast(message);
        if (trimHistory(thread.messages) && historyPaging) thread.hasOlder = true;
        conversations.remove(thread.user);
        conversations.put(thread.user, thread);
        if (screen == Screen.INBOX) refreshInbox();
        if (screen == Screen.CHAT && selected == thread) {
            refreshMessages(true);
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
        heartbeatHandler.removeCallbacks(reconnect);
        if (!recoveringSession) hideKeyboard();
        int current = ++generation;
        connection = new ChatConnection(new ChatConnection.Listener() {
            private void update(Runnable action) {
                runOnUiThread(() -> { if (current == generation) action.run(); });
            }

            @Override public void connected() {
                update(() -> {
                    if (reconnectSecret.isEmpty()) loadRemembered(current);
                    else {
                        account = reconnectAccount;
                        sendLogin(reconnectSecret,false);
                    }
                });
            }

            @Override public void frame(JSONObject frame) { update(() -> receive(frame)); }

            @Override public void disconnected(String reason) { update(() -> finishSession(reason)); }
        });
        connection.connect(address, SERVER_PORT);
        if (!recoveringSession) entryStatus("正在建立 TLS 连接…", false);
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
        if (!signingUp) {
            reconnectAccount = account;
            reconnectSecret = secret;
        }
        sendLogin(secret,signingUp);
    }

    private void sendLogin(String secret, boolean register) {
        try {
            JSONObject login = json("op", register ? "register" : "login", "user", account, "password", secret);
            if (!register) login.put("capabilities", new JSONArray(java.util.Arrays.asList(
                    "idempotent_send","account_sync","history_page","receipts","group_info","retractions","attachments")));
            writeRequest(login);
            pending = register ? Request.REGISTER : Request.LOGIN;
            if (!recoveringSession) entryStatus(register ? "正在注册…" : "正在登录…", false);
        } catch (JSONException | IllegalArgumentException | IllegalStateException e) {
            entryStatus(e.getMessage(), true);
        }
    }

    private void sendMessage() {
        if (!reliableSend && (connection == null || pending != null)) return;
        String text = value(composer);
        if (text.isEmpty() || byteLength(text) > 4096) {
            selected.error = "消息正文须为 1–4096 个 UTF-8 字节";
            renderComposer();
            return;
        }
        if (reliableSend) {
            if (queueMessage(selected.user,0,text,true)) composer.setText("");
            return;
        }
        try {
            writeRequest(json("op", "send", "token", token, "to", selected.user, "text", text));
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
        if (connection == null || token.isEmpty() || selected == null || pending != null ||
                passiveResponses != 0) return;
        long now = System.currentTimeMillis();
        if (active && now - lastTypingSent < 900L) return;
        try {
            JSONObject typing = json("op", "typing", "token", token, "to", selected.user);
            typing.put("active", active);
            writeRequest(typing);
            ++passiveResponses;
            lastTypingSent = now;
        } catch (JSONException | IllegalArgumentException | IllegalStateException ignored) { }
    }

    private void sendReadReceipt(String user) {
        if (connection == null || token.isEmpty() || pending != null || passiveResponses != 0 ||
                !USERNAME.matcher(user).matches()) return;
        try {
            writeRequest(json("op", "message_read", "token", token, "to", user));
            ++passiveResponses;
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
        if (existing != null) {
            existing.name = name;
            return existing;
        }
        GroupConversation created = new GroupConversation(id, name);
        groupConversations.put(id, created);
        return created;
    }

    private String cacheScope() { return endpoint() + "/" + account; }

    private static void readAttachment(Message message, JSONObject frame) {
        JSONObject asset = frame.optJSONObject("attachment");
        if (asset == null || message.retracted) return;
        message.attachmentName = asset.optString("name");
        message.attachmentSize = asset.optLong("size");
    }

    private boolean canSaveAttachment(Message message) {
        return attachments && !message.retracted && message.attachmentName != null && message.id > 0
                && message.attachmentSize > 0 && message.attachmentSize <= AttachmentTransfer.MAX_BYTES;
    }

    private void startAttachmentDownload(Message message) {
        if (!canSaveAttachment(message) || hiddenMessages.contains(message.id)) return;
        if (connection == null || token.isEmpty()) {
            Toast.makeText(this,"连接恢复后可保存附件",Toast.LENGTH_SHORT).show();
            return;
        }
        if (transfer != null || downloadReady != null || pending != null) {
            Toast.makeText(this,"请等待当前操作完成",Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            transfer = AttachmentTransfer.download(message.attachmentName,message.id,message.attachmentSize);
            renderAttachmentProgress();
            transferNext();
        } catch (IOException e) {
            Toast.makeText(this,e.getMessage(),Toast.LENGTH_LONG).show();
        }
    }

    private void addAttachmentProgress(LinearLayout footer) {
        attachmentProgress = ui.column();
        LinearLayout row = ui.row();
        attachmentStatus = preview("", 13, ACCENT, true);
        row.addView(attachmentStatus, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(ui.button("取消传输", false, v -> confirmCancelAttachment()));
        ui.add(attachmentProgress, row, 0);
        attachmentBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        attachmentBar.setMax(100);
        attachmentBar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        ui.add(attachmentProgress, attachmentBar, 0);
        ui.add(footer, attachmentProgress, 0);
        renderAttachmentProgress();
    }

    private void renderAttachmentProgress() {
        if (attachmentProgress == null) return;
        AttachmentTransfer item = transfer;
        attachmentProgress.setVisibility(item == null ? View.GONE : View.VISIBLE);
        if (item == null) return;
        int percent = item.percentComplete();
        String label = (item.uploading() ? "上传 " : "下载 ") + percent + "% · " + item.name;
        if (!TextUtils.equals(attachmentStatus.getText(), label)) attachmentStatus.setText(label);
        if (attachmentBar.getProgress() != percent) attachmentBar.setProgress(percent);
    }

    private void clearActiveTransfer() {
        transfer = null;
        renderAttachmentProgress();
    }

    private void confirmCancelAttachment() {
        AttachmentTransfer item = transfer;
        if (item == null) return;
        showDialog(new AlertDialog.Builder(this).setTitle("取消附件传输？")
                .setNegativeButton("继续",null).setPositiveButton("取消传输",(dialog,which) -> {
                    if (transfer != item) return;
                    clearActiveTransfer();
                    Toast.makeText(this,"已取消附件传输",Toast.LENGTH_SHORT).show();
                }).create());
    }

    private Button attachmentButton(String peer, long group) {
        Button button = ui.button("＋",false,v -> {
            if (transfer != null) {
                confirmCancelAttachment();
                return;
            }
            if (downloadReady != null || pending == Request.ASSET) {
                Toast.makeText(this,"请等待当前操作完成",Toast.LENGTH_SHORT).show();
                return;
            }
            pickerPeer = peer;
            pickerGroup = group;
            pickerGeneration = generation;
            android.content.Intent pick = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT);
            pick.setType("*/*");
            pick.addCategory(android.content.Intent.CATEGORY_OPENABLE);
            startActivityForResult(pick,PICK_ATTACHMENT);
        });
        button.setContentDescription("发送附件或取消传输");
        return button;
    }

    @Override protected void onActivityResult(int request, int result, android.content.Intent data) {
        super.onActivityResult(request,result,data);
        if (request == SAVE_ATTACHMENT) {
            AttachmentTransfer saved = downloadReady;
            downloadReady = null;
            if (result != RESULT_OK || data == null || data.getData() == null || saved == null) return;
            android.net.Uri uri = data.getData();
            CREDENTIAL_IO.execute(() -> {
                try (java.io.OutputStream output = getContentResolver().openOutputStream(uri,"wt")) {
                    if (output == null) throw new java.io.IOException("无法打开保存位置");
                    output.write(saved.bytes);
                    output.flush();
                    runOnUiThread(() -> Toast.makeText(this,"附件已保存",Toast.LENGTH_SHORT).show());
                } catch (java.io.IOException | SecurityException e) {
                    runOnUiThread(() -> Toast.makeText(this,"无法保存附件",Toast.LENGTH_LONG).show());
                }
            });
        }
        if (request != PICK_ATTACHMENT || result != RESULT_OK || data == null || data.getData() == null ||
                pickerGeneration != generation || !attachments) return;
        android.net.Uri uri = data.getData();
        final int pickedGeneration = pickerGeneration;
        final String peer = pickerPeer;
        final long group = pickerGroup;
        CREDENTIAL_IO.execute(() -> {
            try {
                AttachmentTransfer item = AttachmentTransfer.upload(getContentResolver(),uri,peer,group);
                runOnUiThread(() -> {
                    if (pickedGeneration != generation || isDestroyed()) return;
                    if (connection == null || token.isEmpty()) {
                        Toast.makeText(this,"连接恢复后请重新选择附件",Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (transfer != null || downloadReady != null || pending != null) {
                        Toast.makeText(this,"请等待当前操作完成，再选择文件",Toast.LENGTH_LONG).show();
                        return;
                    }
                    transfer = item;
                    renderAttachmentProgress();
                    transferNext();
                });
            } catch (java.io.IOException | SecurityException e) {
                runOnUiThread(() -> Toast.makeText(this,"无法发送附件："
                        + (e instanceof java.io.IOException ? e.getMessage() : "没有文件读取权限"),Toast.LENGTH_LONG).show());
            }
        });
    }

    private void transferNext() {
        if (transfer == null || connection == null || pending != null || token.isEmpty()) return;
        try {
            writeRequest(transfer.request(token));
            pending = Request.ASSET;
        } catch (JSONException | IllegalArgumentException | IllegalStateException e) {
            clearActiveTransfer();
            Toast.makeText(this,"附件请求未完成",Toast.LENGTH_LONG).show();
        }
    }

    private void finishTransfer(JSONObject frame) {
        AttachmentTransfer item = transfer;
        if (item == null) return;
        try {
            item.accept(frame);
            if (!item.complete()) {
                renderAttachmentProgress();
                transferNext();
                return;
            }
            clearActiveTransfer();
            if (item.uploading()) {
                chatStore.queue(cacheScope(),item.peer,item.group,"附件：" + item.name,false,item.assetId);
                if (!sendOutbox()) refreshActiveTimeline();
            } else {
                downloadReady = item;
                android.content.Intent save = new android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT);
                save.addCategory(android.content.Intent.CATEGORY_OPENABLE);
                save.setType("application/octet-stream");
                save.putExtra(android.content.Intent.EXTRA_TITLE,item.name);
                startActivityForResult(save,SAVE_ATTACHMENT);
            }
        } catch (java.io.IOException | IllegalArgumentException | android.database.SQLException
                 | android.content.ActivityNotFoundException e) {
            clearActiveTransfer();
            if (downloadReady == item) downloadReady = null;
            Toast.makeText(this,"附件传输未完成：" + e.getMessage(),Toast.LENGTH_LONG).show();
        }
    }

    private void bindDraft(String peer, long group, String fallback) {
        try {
            composer.setText(chatStore.draft(cacheScope(),peer,group));
        } catch (android.database.SQLException e) {
            composer.setText(fallback);
        }
        composer.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            public void onTextChanged(CharSequence text, int start, int before, int count) { }
            public void afterTextChanged(Editable text) {
                if (account.isEmpty() || byteLength(text.toString()) > 8192) return;
                try { chatStore.draft(cacheScope(),peer,group,text.toString()); }
                catch (android.database.SQLException e) {
                    feedback(chatNotice,"无法保存草稿",true);
                }
            }
        });
    }

    private void showOutbox(String peer, long group) {
        String scope = cacheScope();
        try {
            for (ChatStore.Outgoing item : chatStore.queued(scope,peer,group)) {
                TextView body = ui.text(item.text,16,INK,false);
                body.setTextIsSelectable(true);
                ui.add(messages,body,10);
                LinearLayout actions = ui.row();
                TextView status = ui.text(outboxStatus(item), 12, item.failed ? ERROR : MUTED, false);
                actions.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
                if (!isSending(item)) {
                    if (reliableSend && item.failed)
                        actions.addView(ui.button("重试", false, v -> retryQueued(scope, item)));
                    Button remove = ui.button("移出", false, v -> confirmRemoveQueued(scope, item));
                    remove.setContentDescription("移出这条待发消息");
                    actions.addView(remove);
                }
                ui.add(messages, actions, 2);
            }
        } catch (android.database.SQLException e) {
            ui.add(messages,ui.text("无法读取待发消息",13,MUTED,false),4);
        }
    }

    private boolean isSending(ChatStore.Outgoing item) {
        return sendingItem != null && sendingItem.id.equals(item.id);
    }

    private String outboxStatus(ChatStore.Outgoing item) {
        if (isSending(item)) return "发送中…";
        if (!reliableSend) return "已保留 · 当前服务端不支持发送待发消息";
        if (item.failed) return "发送失败";
        return item.attempted ? "结果待确认 · 将用原消息重试" : "等待发送";
    }

    private void retryQueued(String scope, ChatStore.Outgoing item) {
        if (!reliableSend || !scope.equals(cacheScope()) || isSending(item)) return;
        try {
            if (chatStore.retry(scope, item) && sendOutbox()) return;
            refreshActiveTimeline();
        } catch (android.database.SQLException e) {
            Toast.makeText(this,"无法重试待发消息",Toast.LENGTH_SHORT).show();
        }
    }

    private void confirmRemoveQueued(String scope, ChatStore.Outgoing item) {
        String explanation = item.attempted
                ? "这条消息可能已经提交。移出待发箱只会停止本机重试，不会撤回已发送的消息。"
                : "这条消息尚未尝试发送，移出后不会自动发送。";
        showDialog(new AlertDialog.Builder(this).setTitle("移出待发箱？").setMessage(explanation)
                .setNegativeButton("保留", null).setPositiveButton("移出", (dialog, which) -> {
                    if (!scope.equals(cacheScope())) return;
                    try {
                        if (isSending(item) || !chatStore.removeQueued(scope, item)) {
                            Toast.makeText(this,"待发状态已变化，请重新查看",Toast.LENGTH_SHORT).show();
                        }
                        refreshActiveTimeline();
                    } catch (android.database.SQLException e) {
                        Toast.makeText(this,"无法移出待发消息",Toast.LENGTH_SHORT).show();
                    }
                }).create());
    }

    private void writeRequest(JSONObject frame) {
        connection.send(frame);
        if (pending == null && passiveResponses == 0) {
            heartbeatHandler.removeCallbacks(responseTimeout);
            heartbeatHandler.postDelayed(responseTimeout, 15_000L);
        }
    }

    private boolean queueMessage(String peer, long group, String text, boolean clearDraft) {
        try {
            // Measure the real frame before accepting the draft into the queue.
            JSONObject request = outgoingFrame(new ChatStore.Outgoing(
                    "00000000-0000-0000-0000-000000000000",peer,group,text));
            if (byteLength(request.toString()) + 1 > 8192) {
                Toast.makeText(this,"请求超过 8 KiB",Toast.LENGTH_LONG).show();
                return false;
            }
            chatStore.queue(cacheScope(),peer,group,text,clearDraft);
        } catch (JSONException | android.database.SQLException e) {
            Toast.makeText(this,"无法在本机保存待发消息",Toast.LENGTH_LONG).show();
            return false;
        }
        if (!sendOutbox()) refreshActiveTimeline();
        return true;
    }

    private JSONObject outgoingFrame(ChatStore.Outgoing item) throws JSONException {
        JSONObject request = json("op",item.group > 0 ? "group_send" : "send",
                "token",token.isEmpty() ? "0000000000000000000000000000000000000000000000000000000000000000" : token,
                "text",item.text,"client_msg_id",item.id);
        if (item.group > 0) request.put("group_id",item.group);
        else request.put("to",item.peer);
        if (!item.asset.isEmpty()) request.put("asset_id",item.asset);
        return request;
    }

    private boolean sendOutbox() {
        if (!reliableSend || connection == null || token.isEmpty() || pending != null) return false;
        try {
            String scope = cacheScope();
            ChatStore.Outgoing item = chatStore.next(scope);
            if (item == null) return false;
            JSONObject frame = outgoingFrame(item);
            // Persist the possible handoff before the connection's writer can submit the frame.
            if (!chatStore.beginAttempt(scope, item)) return false;
            writeRequest(frame);
            sendingItem = item;
            pending = Request.OUTBOX_SEND;
        } catch (JSONException | IllegalArgumentException | IllegalStateException | android.database.SQLException e) {
            Toast.makeText(this,"暂时无法发送，消息仍保留在待发箱",Toast.LENGTH_SHORT).show();
            refreshActiveTimeline();
            return false;
        }
        refreshActiveTimeline();
        return true;
    }

    private void finishOutbox(JSONObject frame) throws JSONException {
        ChatStore.Outgoing item = sendingItem;
        sendingItem = null;
        if (item == null) return;
        String status = frame.optString("status");
        long id = frame.optLong("message_id");
        try {
            if (id > 0 && ("queued".equals(status) || "offline".equals(status))) {
                JSONObject event = json("event",item.group > 0 ? "group_message" : "message",
                        "from",account,"to",item.peer,"text",item.text,"client_msg_id",item.id);
                event.put("id",id);
                event.put("group_id",item.group);
                event.put("time",frame.optLong("time"));
                if (frame.has("attachment")) event.put("attachment",frame.getJSONObject("attachment"));
                chatStore.event(cacheScope(),event);
                applyMessageEvent(event,false);
            } else if ("busy".equals(status) || "unavailable".equals(status) || "unauthorized".equals(status)) {
                Toast.makeText(this,"消息保留在待发箱：" + statusText(status),Toast.LENGTH_SHORT).show();
                return; // The next heartbeat or login can retry.
            } else {
                chatStore.failed(cacheScope(),item);
                Toast.makeText(this,statusText(status),Toast.LENGTH_LONG).show();
            }
        } finally {
            refreshActiveTimeline();
        }
        heartbeatHandler.post(this::sendOutbox);
    }

    private void requestSync() {
        if (!accountSync || connection == null || token.isEmpty() || pending != null) return;
        try {
            JSONObject request = json("op","sync","token",token);
            request.put("after_cursor",chatStore.cursor(cacheScope()));
            writeRequest(request);
            pending = Request.SYNC;
        } catch (JSONException | IllegalArgumentException | IllegalStateException | android.database.SQLException e) {
            Toast.makeText(this,"暂时无法同步消息",Toast.LENGTH_SHORT).show();
        }
    }

    private void requestRoomRefresh() {
        if (connection == null || token.isEmpty()) return;
        if (pending != null) {
            roomsDirty = true;
            return;
        }
        roomsDirty = false;
        requestSocial(Request.SYNC_ROOMS,json("op","groups","token",token));
    }

    private void openNotificationSettings() {
        ensureChatChannel();
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED &&
                !getPreferences(MODE_PRIVATE).getBoolean("asked_notifications",false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("asked_notifications",true).apply();
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},43);
            return;
        }
        android.content.Intent settings = new android.content.Intent(Build.VERSION.SDK_INT >= 26
                ? android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS
                : android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        if (Build.VERSION.SDK_INT >= 26) settings.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,getPackageName());
        else settings.setData(android.net.Uri.parse("package:" + getPackageName()));
        startActivity(settings);
    }

    private void ensureChatChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager.class).createNotificationChannel(
                    new android.app.NotificationChannel(CHAT_CHANNEL,"聊天消息",NotificationManager.IMPORTANCE_DEFAULT));
        }
    }

    private Uri notificationTarget(String key) {
        return new Uri.Builder().scheme("chatonline").authority("conversation")
                .appendPath(cacheScope()).appendPath(key).build();
    }

    private void dismissChatNotification(String key) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.cancel(notificationTarget(key).toString(), CHAT_NOTIFICATION_ID);
        // Older builds used an untagged notification ID.
        manager.cancel((account + "/" + key).hashCode());
    }

    private void notifyLive(JSONObject event) {
        String from = event.optString("from");
        long room = event.optLong("group_id");
        String key = ChatStore.conversation(from, room);
        if (foreground || token.isEmpty() || !muteStateLoaded || mutedConversations.contains(key) ||
                event.optBoolean("retracted") ||
                hiddenMessages.contains(event.optLong("id")) || account.equals(from) || !USERNAME.matcher(from).matches() ||
                (room > 0 && !rooms.contains(room))) return;
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (!manager.areNotificationsEnabled()) return;
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        ensureChatChannel();
        Uri target = notificationTarget(key);
        android.content.Intent intent = new android.content.Intent(this,ChatActivity.class)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .setData(target).putExtra(NOTICE_SCOPE,cacheScope())
                .putExtra("notice_peer",from).putExtra("notice_room",room);
        android.app.PendingIntent action = android.app.PendingIntent.getActivity(this,0,intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
        android.app.Notification.Builder notice;
        if (Build.VERSION.SDK_INT >= 26) notice = new android.app.Notification.Builder(this,CHAT_CHANNEL);
        else notice = new android.app.Notification.Builder(this);
        manager.notify(target.toString(),CHAT_NOTIFICATION_ID,notice.setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("ChatOnline").setContentText(room > 0 ? "聊天室有新消息" : "收到新私信")
                .setContentIntent(action).setAutoCancel(true).build());
    }

    private void openNotification() {
        android.content.Intent intent = getIntent();
        if (token.isEmpty() || !cacheScope().equals(intent.getStringExtra(NOTICE_SCOPE))) return;
        String peer = intent.getStringExtra("notice_peer");
        long room = intent.getLongExtra("notice_room",0);
        if (room > 0) {
            if (!rooms.contains(room)) return;
            openGroup(room,groupThread(room).name);
        } else if (peer != null && USERNAME.matcher(peer).matches()) openChat(thread(peer));
        intent.removeExtra(NOTICE_SCOPE);
    }

    @Override protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        openNotification();
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        openNotification();
        if (accountSync) requestRoomRefresh();
    }

    @Override protected void onStop() {
        foreground = false;
        super.onStop();
    }

    private void sendVisibleReceipt() {
        if (!receipts || pending != null || passiveResponses != 0 || connection == null) return;
        boolean reading = screen == Screen.CHAT && selected != null && hasWindowFocus() &&
                timelinePane != null && timelinePane.showingNewest() &&
                selected.syncThrough > Math.max(selected.receiptRequested,selected.localReadThrough);
        if (reading) {
            reportReceipt(selected,true);
            return;
        }
        for (Conversation thread : conversations.values()) {
            if (!thread.user.equals(account) && thread.syncThrough > thread.receivedRequested) {
                reportReceipt(thread,false);
                break;
            }
        }
    }

    private void reportReceipt(Conversation thread, boolean read) {
        long mark = thread.syncThrough;
        try {
            JSONObject request = json("op","receipt","token",token,"peer",thread.user,"kind",read ? "read" : "recv");
            request.put("through_id",mark);
            writeRequest(request);
            ++passiveResponses;
            thread.receivedRequested = mark;
            if (read) thread.receiptRequested = mark;
        } catch (JSONException | IllegalArgumentException | IllegalStateException ignored) { }
    }

    private static void updateReceiptLabels(Conversation thread) {
        for (Message message : thread.messages) {
            if (message.outgoing && message.id > 0) {
                message.read = message.id <= thread.readThrough;
                message.delivered = message.id <= thread.deliveredThrough;
            }
        }
    }

    private void finishSync(JSONObject response) throws JSONException {
        JSONArray events = response.optJSONArray("events");
        if (!"ok".equals(response.optString("status")) || events == null) return;
        long previous = chatStore.cursor(cacheScope());
        long cursor = response.getLong("next_cursor");
        boolean more = response.optBoolean("has_more");
        if (cursor < previous || (more && cursor == previous))
            throw new JSONException("Invalid sync cursor");
        chatStore.page(cacheScope(),events,cursor);
        for (int i = 0; i < events.length(); ++i) {
            JSONObject event = events.getJSONObject(i);
            applyMessageEvent(event,true);
            recordSyncedIncoming(event);
        }
        refreshActiveTimeline();
        heartbeatHandler.post(more ? this::requestSync : () -> {
            if (!sendOutbox()) sendVisibleReceipt();
        });
    }

    private void recordSyncedIncoming(JSONObject event) {
        if ("message".equals(event.optString("event")) && event.optLong("group_id") == 0) {
            String from = event.optString("from");
            if (!account.equals(from) && USERNAME.matcher(from).matches()) {
                Conversation thread = thread(from);
                thread.syncThrough = Math.max(thread.syncThrough,event.optLong("id"));
            }
        }
    }

    private void requestReceipts(String after) {
        requestSocial(Request.RECEIPTS_STATE,json("op","receipts_state","token",token,"after_peer",after));
    }

    private void receiveReceiptState(JSONObject frame) {
        JSONArray states = frame.optJSONArray("states");
        String last = "";
        for (int i = 0; states != null && i < states.length(); ++i) {
            JSONObject state = states.optJSONObject(i);
            if (state == null) continue;
            String peer = state.optString("peer");
            if (!USERNAME.matcher(peer).matches()) continue;
            last = peer;
            Conversation thread = thread(peer);
            thread.deliveredThrough = Math.max(thread.deliveredThrough,state.optLong("received"));
            thread.readThrough = Math.max(thread.readThrough,state.optLong("read"));
            applyLocalRead(thread,state.optLong("local_read"));
            updateReceiptLabels(thread);
        }
        if (frame.optBoolean("has_more") && !last.isEmpty()) requestReceipts(last);
        else {
            refreshActiveTimeline();
            requestSync();
        }
    }

    private static void applyLocalRead(Conversation thread, long mark) {
        if (mark <= thread.localReadThrough) return;
        thread.localReadThrough = mark;
        thread.unread = (int)thread.messages.stream().filter(message ->
                !message.outgoing && !message.retracted && message.id > mark).count();
    }

    private void applyMessageEvent(JSONObject frame, boolean countUnread) {
        String from = frame.optString("from");
        boolean outgoing = account.equals(from);
        long groupId = frame.optLong("group_id");
        boolean marker = "retracted".equals(frame.optString("event"));
        boolean retracted = marker || frame.optBoolean("retracted");
        long id = marker ? frame.optLong("target_id") : frame.optLong("id");
        if (hiddenMessages.contains(id)) return;
        String text = retracted ? "消息已撤回" : frame.optString("text");
        long seconds = frame.optLong("time");
        if (groupId > 0) {
            if (accountSync && (!rooms.contains(groupId) || id <= roomStarts.getOrDefault(groupId,0L))) return;
            GroupConversation group = groupThread(groupId);
            if (updateExisting(group.messages,id,retracted)) return;
            Message message = Message.group(text, from, outgoing, retracted, seconds, id);
            readAttachment(message,frame);
            appendInOrder(group.messages,message);
            if (trimHistory(group.messages) && historyPaging) group.hasOlder = true;
            if (!retracted && !outgoing && countUnread && (screen != Screen.GROUP_CHAT || selectedGroup != group))
                group.unread = Math.min(100,group.unread + 1);
        } else {
            String peer = outgoing ? frame.optString("to",from) : from;
            if (!USERNAME.matcher(peer).matches()) return;
            Conversation thread = thread(peer);
            if (updateExisting(thread.messages,id,retracted)) return;
            if (!retracted && countUnread && !outgoing && id > thread.localReadThrough &&
                    (screen != Screen.CHAT || selected != thread))
                thread.unread = Math.min(100,thread.unread + 1);
            Message message = new Message(text,outgoing,seconds,id);
            message.retracted = retracted;
            readAttachment(message,frame);
            message.read = outgoing && id > 0 && id <= thread.readThrough;
            message.delivered = outgoing && id > 0 && id <= thread.deliveredThrough;
            appendInOrder(thread.messages,message);
            if (trimHistory(thread.messages) && historyPaging) thread.hasOlder = true;
            conversations.remove(thread.user);
            conversations.put(thread.user,thread);
        }
    }

    private static boolean updateExisting(ArrayDeque<Message> timeline, long id, boolean retracted) {
        if (id <= 0) return false;
        for (Message message : timeline) {
            if (message.id != id) continue;
            if (retracted) {
                message.text = "消息已撤回";
                message.retracted = true;
                message.attachmentName = null;
                message.attachmentSize = 0;
            }
            return true;
        }
        return false;
    }

    private static void appendInOrder(ArrayDeque<Message> timeline, Message message) {
        if (timeline.isEmpty() || message.id <= 0 || timeline.peekLast().id < message.id) {
            timeline.addLast(message);
        } else {
            ArrayDeque<Message> incoming = new ArrayDeque<>();
            incoming.addLast(message);
            mergeHistory(timeline,incoming);
        }
    }

    private boolean trimHistory(ArrayDeque<Message> timeline) {
        if (timeline.size() <= MAX_MESSAGES) return false;
        boolean open = (screen == Screen.CHAT && selected != null && selected.messages == timeline) ||
                (screen == Screen.GROUP_CHAT && selectedGroup != null && selectedGroup.messages == timeline);
        // Do not evict the visible anchor or matching rows while reading older messages.
        if (open && (timelinePane.refreshing || !timelinePane.followingLatest() || timelinePane.search != null)) {
            return false;
        }
        while (timeline.size() > MAX_MESSAGES) timeline.removeFirst();
        return true;
    }

    private void refreshActiveTimeline() {
        if (screen == Screen.INBOX) refreshInbox();
        if (screen == Screen.CHAT && selected != null) {
            refreshMessages(true);
            renderComposer();
        }
        if (screen == Screen.GROUP_CHAT && selectedGroup != null) {
            refreshGroupMessages(true);
            renderGroupComposer();
        }
    }

    private void receive(JSONObject frame) {
        if (frame.has("event")) {
            String from = frame.optString("from");
            if (receipts && "receipt".equals(frame.optString("event"))) {
                boolean own = account.equals(from);
                Conversation thread = conversations.get(own ? frame.optString("to") : from);
                if (thread != null) {
                    if (own) applyLocalRead(thread,frame.optLong("read"));
                    else {
                        thread.readThrough = Math.max(thread.readThrough,frame.optLong("read"));
                        thread.deliveredThrough = Math.max(thread.deliveredThrough,frame.optLong("received"));
                        updateReceiptLabels(thread);
                    }
                    refreshActiveTimeline();
                }
                return;
            }
            if (accountSync && "groups_changed".equals(frame.optString("event"))) {
                long id = frame.optLong("group_id");
                if (id > 0 && !frame.optBoolean("member")) {
                    rooms.remove(id);
                    groupConversations.remove(id);
                    dismissChatNotification(ChatStore.conversation("", id));
                    if (selectedGroup != null && selectedGroup.id == id) {
                        selectedGroup = null;
                        show(Screen.DISCOVER);
                    }
                    refreshActiveTimeline();
                }
                requestRoomRefresh();
                return;
            }
            if (!token.isEmpty() && "typing".equals(frame.optString("event"))
                    && screen == Screen.CHAT && selected != null && selected.user.equals(from)) {
                boolean active = frame.optBoolean("active", true);
                heartbeatHandler.removeCallbacks(clearTyping);
                feedback(chatNotice, active ? "对方正在输入…" : "", false);
                if (active) heartbeatHandler.postDelayed(clearTyping, 2500L);
                return;
            }
            if (!token.isEmpty() && "message_read".equals(frame.optString("event"))) {
                // Legacy notifications do not identify any specific message.
                return;
            }
            if (!token.isEmpty() && "friend_request".equals(frame.optString("event"))) {
                Toast.makeText(this, from + " 发来了好友请求", Toast.LENGTH_LONG).show();
                return;
            }
            if (accountSync && ("message".equals(frame.optString("event")) ||
                    "group_message".equals(frame.optString("event")) ||
                    "retracted".equals(frame.optString("event")))) {
                try {
                    chatStore.event(cacheScope(),frame);
                    applyMessageEvent(frame,true);
                    refreshActiveTimeline();
                    if (!"retracted".equals(frame.optString("event"))) notifyLive(frame);
                } catch (JSONException | android.database.SQLException e) {
                    Toast.makeText(this,"本机保存失败，将在同步时再试",Toast.LENGTH_SHORT).show();
                }
                return;
            }
            if (!token.isEmpty() && "group_message".equals(frame.optString("event"))) {
                long groupId = frame.optLong("group_id");
                GroupConversation group = groupThread(groupId);
                group.messages.addLast(Message.group(frame.optString("text"), from, account.equals(from),
                    frame.optBoolean("retracted"), frame.optLong("time"), frame.optLong("id")));
                if (trimHistory(group.messages) && historyPaging) group.hasOlder = true;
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
                addMessage(thread, new Message(frame.optString("text"), false, frame.optLong("time"),
                        frame.optLong("id")));
                if (screen == Screen.CHAT && selected == thread) sendReadReceipt(from);
            }
            return;
        }

        if (passiveResponses > 0) {
            --passiveResponses;
            if (pending == null) {
                heartbeatHandler.removeCallbacks(responseTimeout);
                heartbeatHandler.post(this::sendVisibleReceipt);
            }
            return;
        }
        heartbeatHandler.removeCallbacks(responseTimeout);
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
                    boolean resumed = recoveringSession;
                    recoveringSession = false;
                    token = sessionToken;
                    JSONArray capabilities = frame.optJSONArray("capabilities");
                    reliableSend = supports(capabilities,"idempotent_send");
                    accountSync = supports(capabilities,"account_sync");
                    receipts = supports(capabilities,"receipts");
                    historyPaging = supports(capabilities,"history_page");
                    roomDetails = supports(capabilities,"group_info");
                    canRetract = supports(capabilities,"retractions");
                    attachments = supports(capabilities,"attachments");
                    try { hiddenMessages = chatStore.hidden(cacheScope()); }
                    catch (android.database.SQLException e) { hiddenMessages.clear(); }
                    boolean manual = screen == Screen.AUTH;
                    reconnectAttempt = 0;
                    startHeartbeat();
                    if (manual) {
                        rememberAccount = rememberPassword.isChecked();
                        if (rememberAccount) saveRemembered(value(password), false);
                    }
                    remembered = null;
                    if (password != null) password.setText("");
                    if (!resumed) {
                        pinnedConversations.clear();
                        mutedConversations.clear();
                        muteStateLoaded = false;
                        try {
                            pinnedConversations.addAll(chatStore.pins(cacheScope()));
                            mutedConversations.addAll(chatStore.mutes(cacheScope()));
                            muteStateLoaded = true;
                        } catch (android.database.SQLException e) {
                            Toast.makeText(this,"无法读取本机会话设置",Toast.LENGTH_SHORT).show();
                        }
                        show(Screen.INBOX);
                    } else refreshActiveTimeline();
                    if (accountSync) {
                        restoreCache = !resumed;
                        requestRoomRefresh();
                    } else {
                        requestRoomRefresh();
                        heartbeatHandler.post(this::sendOutbox);
                    }
                } else {
                    reconnectSecret = "";
                    reconnectAccount = "";
                    if (recoveringSession) {
                        recoveringSession = false;
                        connection.abort(statusText(status));
                    } else {
                        if (screen != Screen.AUTH) loadRemembered(generation);
                        entryStatus(statusText(status), true);
                    }
                }
                break;
            case SEND:
                completeSend(frame);
                break;
            case SYNC:
            case OUTBOX_SEND:
                try {
                    if (request == Request.SYNC) finishSync(frame);
                    else finishOutbox(frame);
                } catch (JSONException | android.database.SQLException e) {
                    Toast.makeText(this,"未能保存同步或发送结果",Toast.LENGTH_SHORT).show();
                }
                break;
            case ASSET:
                finishTransfer(frame);
                break;
            case RECEIPTS_STATE:
                receiveReceiptState(frame);
                break;
            case CHANGE_PASSWORD:
                if ("ok".equals(status)) reconnectSecret = "";
                if (passwordChange != null) passwordChange.complete(status);
                break;
            case PING:
                if (screen == Screen.CONTACTS && contactsLoaded && pending == null)
                    requestSocial(Request.FRIEND_STATUS, json("op", "friend_status", "token", token));
                break;
            case FRIEND_ADD:
            case FRIEND_REQUEST:
            case FRIEND_REQUESTS:
            case OPEN_REQUESTS:
            case SYNC_ROOMS:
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
            case GROUP_INFO:
            case GROUP_RENAME:
            case RETRACT:
            case HISTORY_CHAT:
            case HISTORY_GROUP:
                completeSocial(request, frame);
                break;
        }
        if (roomsDirty && pending == null) requestRoomRefresh();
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
            addMessage(thread, new Message(text, true, frame.optLong("time"), messageId));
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
        heartbeatHandler.removeCallbacks(responseTimeout);
        heartbeatHandler.removeCallbacks(reconnect);
        boolean changeUnconfirmed = pending == Request.CHANGE_PASSWORD;
        boolean explicitDisconnect = "已断开".equals(reason);
        boolean retry = !reconnectSecret.isEmpty() && !changeUnconfirmed && !explicitDisconnect
                && !reason.contains("TLS") && reconnectAttempt < 6;
        if (retry && (recoveringSession || (!token.isEmpty() && reliableSend))) {
            connection = null;
            pending = null;
            pendingThread = null;
            pendingGroup = null;
            passiveResponses = 0;
            historyThread = null;
            historyGroup = null;
            sendingItem = null;
            clearActiveTransfer();
            token = "";
            recoveringSession = true;
            refreshActiveTimeline();
            scheduleReconnect();
            return;
        }
        if (!token.isEmpty() || recoveringSession || explicitDisconnect) {
            getSystemService(NotificationManager.class).cancelAll();
            getIntent().removeExtra(NOTICE_SCOPE);
        }
        recoveringSession = false;
        if (activeDialog != null) activeDialog.dismiss();
        hideKeyboard();
        connection = null;
        pending = null;
        passiveResponses = 0;
        historyThread = null;
        historyGroup = null;
        pendingGroup = null;
        accountSync = false;
        reliableSend = false;
        historyPaging = false;
        receipts = false;
        roomDetails = false;
        canRetract = false;
        attachments = false;
        transfer = null;
        downloadReady = null;
        hiddenMessages.clear();
        pinnedConversations.clear();
        mutedConversations.clear();
        muteStateLoaded = false;
        inboxFilter = InboxFilter.ALL;
        inboxQuery = "";
        roomsDirty = false;
        restoreCache = false;
        sendingItem = null;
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
        rooms.clear();
        roomStarts.clear();
        contacts.clear();
        contactsLoaded = false;
        entryMessage = changeUnconfirmed ? reason + "，无法确认密码是否已修改" : reason;
        entryError = !explicitDisconnect;
        show(Screen.CONNECT);
        if (retry) {
            scheduleReconnect();
        } else {
            reconnectSecret = "";
            reconnectAccount = "";
        }
    }

    private void scheduleReconnect() {
        long delay = (1L << reconnectAttempt++) * 1000L;
        heartbeatHandler.postDelayed(reconnect,delay + new java.util.Random().nextInt(450));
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

    private static boolean supports(JSONArray capabilities, String name) {
        if (capabilities == null) return false;
        for (int i = 0; i < capabilities.length(); ++i)
            if (name.equals(capabilities.optString(i))) return true;
        return false;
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
        heartbeatHandler.removeCallbacksAndMessages(null);
        chatStore.close();
        super.onDestroy();
    }
}
