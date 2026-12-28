package com.dsh.cloudgame.lsp;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

import java.util.ArrayList;
import java.util.Map;
import java.util.Set;

/**
 * 只读配置桥（兜底）：把模块 App 的 SharedPreferences 提供给云游戏客户端 / 米游社进程里的 Hook。
 * 正常路径是 LSPosed New XSharedPreferences；本 Provider 只在它读不到配置时被
 * {@link ModulePrefs#loadViaProvider(android.content.Context)} 查询。
 *
 * 只暴露非敏感的模块开关配置，不提供任何写操作（insert/update/delete 均为空实现）；
 * exported=true 是为了让目标 App 进程能查询。
 * authority 固定为 {@link ModuleInfo#PREFS_AUTHORITY}（见 AndroidManifest.xml）。
 */
public final class PrefsProvider extends ContentProvider {

    /** ContentResolver.call 的方法名：一次返回全部配置（Bundle，key -> 值）。 */
    public static final String METHOD_GET_ALL = "getAll";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (!METHOD_GET_ALL.equals(method)) {
            return super.call(method, arg, extras);
        }
        Bundle result = new Bundle();
        try {
            if (getContext() == null) {
                return result;
            }
            SharedPreferences prefs = ModulePrefs.ui(getContext());
            for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();
                if (key == null || value == null) {
                    continue;
                }
                if (value instanceof Boolean) {
                    result.putBoolean(key, (Boolean) value);
                } else if (value instanceof Integer) {
                    result.putInt(key, (Integer) value);
                } else if (value instanceof Long) {
                    result.putLong(key, (Long) value);
                } else if (value instanceof Float) {
                    result.putFloat(key, (Float) value);
                } else if (value instanceof String) {
                    result.putString(key, (String) value);
                } else if (value instanceof Set) {
                    ArrayList<String> list = new ArrayList<>();
                    for (Object item : (Set<?>) value) {
                        list.add(String.valueOf(item));
                    }
                    result.putStringArrayList(key, list);
                }
            }
        } catch (Throwable ignored) {
            // 读不到就返回空 Bundle，Hook 侧走默认值
        }
        return result;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
