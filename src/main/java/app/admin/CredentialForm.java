package app.admin;

import app.core.CredentialConfig;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.util.MultiValueMap;

final class CredentialForm {
    private final MultiValueMap<String, String> fields;

    CredentialForm(MultiValueMap<String, String> fields) {
        this.fields = fields;
    }

    CredentialConfig merge(CredentialConfig current, String revision) {
        String submitted = single("revision");
        if (!submitted.isEmpty() && !submitted.equals(revision)) {
            throw new IllegalArgumentException("凭据已更新，请刷新后重新编辑。");
        }
        var cookies = new LinkedHashMap<>(current.bilibiliUidCookies());
        var names = new LinkedHashMap<>(current.bilibiliUidNames());
        var keys = fields.getOrDefault("uidKey", List.of());
        var values = fields.getOrDefault("uidCookie", List.of());
        var labels = fields.getOrDefault("uidName", List.of());
        if (keys.size() != values.size() || (!labels.isEmpty() && labels.size() != keys.size())) {
            throw new IllegalArgumentException("UID 与凭据行不匹配，请刷新后重试。");
        }
        var seen = new HashSet<String>();
        for (int i = 0; i < keys.size(); i++) {
            String uid = keys.get(i).strip();
            String value = values.get(i).strip();
            String name = labels.isEmpty() ? names.getOrDefault(uid, "") : labels.get(i).strip();
            boolean remove = fields.getOrDefault("removeUid", List.of()).contains(uid);
            if (uid.isEmpty() && value.isEmpty() && name.isEmpty()) continue;
            if (!seen.add(uid) || (!cookies.containsKey(uid) && (!uid.matches("[0-9]+") || value.isEmpty()))) {
                throw new IllegalArgumentException("请检查 UID 是否重复，新增行需要数字 UID 和 Cookie。");
            }
            if (remove) {
                if (!value.isEmpty()) throw new IllegalArgumentException("不能同时删除和替换 UID 凭据。");
                cookies.remove(uid);
                names.remove(uid);
            } else {
                if (!value.isEmpty()) cookies.put(uid, cookie(value));
                if (name.isEmpty()) names.remove(uid);
                else names.put(uid, name);
            }
        }
        var updated = new CredentialConfig(global("bilibiliCookie", current.bilibiliCookie()), cookies, names,
                global("twitterCookie", current.twitterCookie()));
        // Unversioned clients may add missing values, but cannot overwrite existing secrets or names.
        if (submitted.isEmpty() && (!updated.bilibiliUidCookies().entrySet()
                .containsAll(current.bilibiliUidCookies().entrySet())
                || !updated.bilibiliUidNames().entrySet().containsAll(current.bilibiliUidNames().entrySet())
                || changed(current.bilibiliCookie(), updated.bilibiliCookie())
                || changed(current.twitterCookie(), updated.twitterCookie()))) {
            throw new IllegalArgumentException("请刷新凭据管理页后再修改已有凭据。");
        }
        return updated;
    }

    private boolean changed(String previous, String value) {
        return !previous.isEmpty() && !previous.equals(value);
    }

    private String global(String key, String previous) {
        String value = single(key);
        if (fields.containsKey("remove-" + key)) {
            if (!value.isEmpty()) throw new IllegalArgumentException("不能同时删除和替换凭据。");
            return "";
        }
        return value.isEmpty() ? previous : cookie(value);
    }

    private String single(String key) {
        var values = fields.getOrDefault(key, List.of());
        if (values.size() > 1) throw new IllegalArgumentException("字段重复，请刷新后重试。");
        return values.isEmpty() ? "" : values.getFirst().strip();
    }

    private String cookie(String value) {
        if (value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Cookie 不能包含换行或控制字符。");
        }
        return value;
    }
}
