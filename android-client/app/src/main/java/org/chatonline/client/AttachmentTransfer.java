package org.chatonline.client;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.json.JSONException;
import org.json.JSONObject;

/** Carries one bounded transfer; each wire request stays within the v1 frame limit. */
final class AttachmentTransfer {
    static final int MAX_BYTES = 5 * 1024 * 1024;
    private static final int CHUNK = 3072;
    final String name, peer, assetId;
    final long group, messageId;
    final byte[] bytes;
    int offset;

    private AttachmentTransfer(String name, String peer, long group, long messageId, byte[] bytes) {
        this.name = name;
        this.peer = peer;
        this.group = group;
        this.messageId = messageId;
        this.bytes = bytes;
        this.assetId = messageId == 0 ? UUID.randomUUID().toString() : "";
    }

    static AttachmentTransfer upload(ContentResolver resolver, Uri uri, String peer, long group) throws IOException {
        String name = "附件";
        try (Cursor row = resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)) {
            if (row != null && row.moveToFirst() && !row.isNull(0)) name = cleanName(row.getString(0));
        }
        try (InputStream input = resolver.openInputStream(uri);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            if (input == null) throw new IOException("无法读取附件");
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > MAX_BYTES) throw new IOException("附件不能超过 5 MiB");
                output.write(buffer,0,count);
            }
            if (output.size() == 0) throw new IOException("不能发送空文件");
            return new AttachmentTransfer(name,peer,group,0,output.toByteArray());
        }
    }

    static AttachmentTransfer download(String name, long id, long size) throws IOException {
        if (id <= 0 || size < 1 || size > MAX_BYTES) throw new IOException("附件大小无效");
        return new AttachmentTransfer(cleanName(name),"",0,id,new byte[(int)size]);
    }

    private static String cleanName(String input) {
        String name = input.replaceAll("[\\p{Cntrl}/\\\\]","_").trim();
        while (name.getBytes(StandardCharsets.UTF_8).length > 144) {
            name = name.substring(0,name.offsetByCodePoints(name.length(),-1));
        }
        return name.isEmpty() || ".".equals(name) || "..".equals(name) ? "附件" : name;
    }

    boolean uploading() { return messageId == 0; }
    boolean complete() { return offset == bytes.length; }
    int percentComplete() { return offset * 100 / bytes.length; }

    JSONObject request(String token) throws JSONException {
        JSONObject request = new JSONObject().put("op",uploading() ? "asset_put" : "asset_get")
                .put("token",token).put("offset",offset);
        if (uploading()) {
            int count = Math.min(bytes.length - offset,CHUNK);
            return request.put("asset_id",assetId).put("name",name).put("size",bytes.length)
                    .put("data",Base64.encodeToString(bytes,offset,count,Base64.NO_WRAP));
        }
        return request.put("message_id",messageId);
    }

    void accept(JSONObject response) throws IOException {
        if (!"ok".equals(response.optString("status"))) {
            if ("storage_full".equals(response.optString("status"))) throw new IOException("附件空间已满");
            throw new IOException("附件传输未完成，请重试");
        }
        int count = Math.min(bytes.length-offset,CHUNK);
        if (response.optLong("next_offset",-1) != offset + count) throw new IOException("附件偏移量不一致");
        if (!uploading()) {
            byte[] chunk = Base64.decode(response.optString("data"),Base64.DEFAULT);
            if (chunk.length != count || response.optLong("size") != bytes.length)
                throw new IOException("附件长度不一致");
            System.arraycopy(chunk,0,bytes,offset,count);
        }
        offset += count;
    }
}
