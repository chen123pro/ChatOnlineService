package org.chatonline.client;

import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONException;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;

public final class ChatActivity extends Activity {
    private EditText host, port, name, password, recipient, body;
    private Button link, register, login, send;
    private TextView state, history;
    private LinearLayout panel;
    private ChatConnection connection;
    private String token = "";
    private boolean connected, pending;
    private int generation;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        ScrollView scroll = new ScrollView(this);
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        panel.setPadding(pad, pad, pad, pad);
        scroll.addView(panel);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        setContentView(scroll);
        host = input("服务器 IPv4 地址", InputType.TYPE_CLASS_TEXT);
        port = input("对外端口", InputType.TYPE_CLASS_NUMBER);
        link = button("连接", v -> toggleConnection());
        state = label("未连接");
        name = input("用户名（字母、数字或下划线）", InputType.TYPE_CLASS_TEXT);
        password = input("密码（12–128 字节）", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        register = button("注册", v -> authenticate("register"));
        login = button("登录", v -> authenticate("login"));
        recipient = input("收件人", InputType.TYPE_CLASS_TEXT);
        body = input("消息", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        send = button("发送私聊", v -> {
            String message = value(body);
            if (message.isEmpty() || message.getBytes(StandardCharsets.UTF_8).length > 4096) {
                state.setText("消息长度须为 1–4096 字节"); return;
            }
            submit(json("op","send","token",token,"to",value(recipient),"text",message));
        });
        history = label("");
        render();
    }

    private EditText input(String hint, int type) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(type);
        input.setHint(hint);
        input.setSaveEnabled(false);
        panel.addView(input);
        return input;
    }

    private Button button(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(listener);
        panel.addView(b);
        return b;
    }

    private TextView label(String text) {
        TextView label = new TextView(this);
        label.setText(text);
        panel.addView(label);
        return label;
    }

    private static String value(EditText field) { return field.getText().toString(); }

    private static JSONObject json(String... pairs) {
        JSONObject obj = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) obj.put(pairs[i], pairs[i + 1]);
        } catch (JSONException e) { throw new IllegalArgumentException("请求格式错误", e); }
        return obj;
    }

    private void render() {
        link.setText(connection == null ? "连接" : "断开");
        host.setEnabled(connection == null);
        port.setEnabled(connection == null);
        boolean canLogin = connected && token.isEmpty() && !pending;
        register.setEnabled(canLogin);
        login.setEnabled(canLogin);
        send.setEnabled(connected && !token.isEmpty() && !pending);
    }

    private void toggleConnection() {
        if (connection != null) { connection.close(); return; }
        String ip = value(host).trim();
        int number;
        try { number = Integer.parseInt(value(port)); }
        catch (NumberFormatException e) { number = 0; }
        if (!android.util.Patterns.IP_ADDRESS.matcher(ip).matches() || !ip.contains(".")
                || number < 1 || number > 65535) {
            state.setText("请输入有效的服务器 IPv4 地址和端口"); return;
        }
        int current = ++generation;
        connection = new ChatConnection(new ChatConnection.Listener() {
            private void ui(Runnable update) {
                runOnUiThread(() -> { if (current == generation) { update.run(); render(); } });
            }
            public void connected() { ui(() -> { connected = true; state.setText("已加密连接，请登录"); }); }
            public void frame(JSONObject frame) { ui(() -> receive(frame)); }
            public void disconnected(String reason) {
                ui(() -> {
                    generation++;
                    connection = null;
                    connected = false;
                    pending = false;
                    token = "";
                    history.setText("");
                    state.setText(reason);
                });
            }
        });
        state.setText("正在建立 TLS 连接…");
        render();
        connection.connect(ip, number);
    }

    private void authenticate(String op) {
        submit(json("op",op,"user",value(name),"password",value(password)));
    }

    private void submit(JSONObject request) {
        try {
            connection.send(request);
            pending = true;
            render();
        } catch (IllegalArgumentException | IllegalStateException e) { state.setText(e.getMessage()); }
    }

    private void receive(JSONObject frame) {
        if ("message".equals(frame.optString("event"))) {
            String text = history.getText() + frame.optString("from") + "：" + frame.optString("text") + "\n";
            history.setText(text.substring(Math.max(0, text.length() - 16384)));
            return;
        }
        pending = false;
        String status = frame.optString("status");
        if (frame.has("token") && status.equals("ok")) {
            token = frame.optString("token");
            password.setText("");
            state.setText("已登录");
        } else if (status.equals("ok")) {
            state.setText("注册成功，请登录");
        } else if (status.equals("queued")) {
            body.setText("");
            state.setText("消息已进入收件人的发送队列");
        } else if (status.equals("offline")) {
            state.setText("收件人不在线，消息未发送");
        } else {
            state.setText("请求未完成：" + status);
        }
    }

    @Override protected void onDestroy() {
        ++generation;
        if (connection != null) connection.close();
        super.onDestroy();
    }
}
