package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Field;
import com.newform.studio.platform.Definition.Format;
import com.newform.studio.platform.Definition.Module;
import org.jooq.DSLContext;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.newform.studio.platform.Definition.Kind.FILE;
import static com.newform.studio.platform.Definition.require;

final class Attachments {
    record FileInfo(UUID id, String name, int size) {}
    record Upload(String name, byte[] content) {}
    record Metadata(String name, Format format, int size, String digest) {}

    static Map<String, List<Metadata>> validate(Module module, Map<String, List<Upload>> files) {
        var result = new LinkedHashMap<String, List<Metadata>>();
        long total = 0;
        for (var item : files.entrySet()) {
            Field f = module.field(item.getKey());
            require(f.type() == FILE, "只能向附件字段上传文件");
            var policy = f.file();
            require(!item.getValue().isEmpty() && item.getValue().size() <= (policy.multiple() ? 5 : 1),
                    f.label() + "：附件数量超限");
            var metadata = new ArrayList<Metadata>();
            for (var upload : item.getValue()) {
                int size = upload.content.length;
                total += size;
                require(total <= 10 * 1024 * 1024, "一次提交的附件不能超过 10 MB");
                require(size > 0 && size <= policy.maxSizeKB() * 1024, f.label() + "：附件为空或超过大小限制");
                var format = format(upload);
                require(policy.accept().contains(format), f.label() + "：未允许该文件类型");
                metadata.add(new Metadata(upload.name, format, size, digest(upload.content)));
            }
            result.put(f.id(), metadata);
        }
        return result;
    }

    private static Format format(Upload upload) {
        String name = upload.name;
        require(name != null && name.length() <= 150 && name.matches("[^\\\\/:*?\"<>|\\p{Cntrl}\\p{Cf}]+\\.[a-zA-Z]+"),
                "附件名称无效");
        byte[] data = upload.content;
        switch (name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)) {
            case "txt" -> {
                try {
                    var text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data));
                    require(text.chars().noneMatch(c -> c == 0), "文本附件含空字符");
                    return Format.TXT;
                } catch (CharacterCodingException e) {
                    throw new IllegalArgumentException("文本附件须为 UTF-8", e);
                }
            }
            case "pdf" -> {
                if (startsWith(data, "255044462d")) return Format.PDF;
            }
            case "png" -> {
                if (startsWith(data, "89504e470d0a1a0a")) return Format.PNG;
            }
            case "jpg", "jpeg" -> {
                if (startsWith(data, "ffd8ff")) return Format.JPEG;
            }
        }
        throw new IllegalArgumentException("不支持的附件格式或文件头与扩展名不符");
    }

    private static boolean startsWith(byte[] data, String signature) {
        byte[] prefix = HexFormat.of().parseHex(signature);
        return data.length > prefix.length && Arrays.equals(data, 0, prefix.length, prefix, 0, prefix.length);
    }

    private static String digest(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static void replace(DSLContext tx, UUID app, Module module, UUID id, Records.Command cmd,
                        Map<String, List<Upload>> uploads, Map<String, List<Metadata>> metadata) {
        int revision = cmd.revision() + 1;
        for (var f : module.fields()) {
            if (f.type() != FILE) continue;
            var files = metadata.getOrDefault(f.id(), List.of());
            boolean clear = cmd.values().containsKey(f.id());
            require(!clear || "".equals(cmd.values().get(f.id())) && files.isEmpty(), "不能指定既有附件或同时清空并上传");
            if (!clear && files.isEmpty() && cmd.operation() == Records.Operation.UPDATE) continue;
            require(!f.required() || !files.isEmpty(), f.label() + "必须上传附件");
            if (cmd.operation() == Records.Operation.UPDATE) {
                tx.execute("""
                        update nf_attachment set replaced_at_revision=? where app_id=? and module_id=? and record_id=?
                        and field_id=? and replaced_at_revision is null
                        """, revision, app, module.id(), id, f.id());
            }
            for (int index = 0; index < files.size(); index++) {
                var file = files.get(index);
                tx.execute("""
                        insert into nf_attachment(app_id,module_id,record_id,field_id,revision,ordinal,filename,format,size_bytes,digest,content)
                        values(?,?,?,?,?,?,?,?,?,?,?)
                        """, app, module.id(), id, f.id(), revision, index, file.name, file.format.name(), file.size,
                        file.digest, uploads.get(f.id()).get(index).content);
            }
        }
    }

    static void load(DSLContext tx, UUID app, Module module, List<Records.Row> rows) {
        var fields = module.fields().stream().filter(f -> f.type() == FILE).map(Field::id).toArray(String[]::new);
        if (fields.length == 0) return;
        var byId = rows.stream().collect(Collectors.toMap(Records.Row::id, Records.Row::files));
        for (var file : tx.fetch("""
                select record_id,field_id,id,filename,size_bytes from nf_attachment where app_id=? and module_id=?
                and record_id=any(?::uuid[]) and field_id=any(?::text[]) and replaced_at_revision is null order by ordinal
                """, app, module.id(), byId.keySet().toArray(UUID[]::new), fields)) {
            byId.get(file.get(0, UUID.class)).computeIfAbsent(file.get(1, String.class), key -> new ArrayList<>())
                    .add(new FileInfo(file.get(2, UUID.class), file.get(3, String.class), file.get(4, int.class)));
        }
    }
}
