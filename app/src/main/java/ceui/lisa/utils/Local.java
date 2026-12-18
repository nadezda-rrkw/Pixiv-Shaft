package ceui.lisa.utils;

import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import ceui.lisa.activities.Shaft;
import ceui.lisa.core.JavaAsync;
import ceui.lisa.http.DohEndpointConfig;
import ceui.lisa.http.HttpDns;
import ceui.lisa.database.AppDatabase;
import ceui.lisa.database.DownloadDao;
import ceui.lisa.database.UserEntity;
import ceui.pixiv.api.model.AccountResponse;
import ceui.pixiv.session.SessionManager;
import timber.log.Timber;

/**
 * A class deal with the {@link AccountResponse} and APP {@link Settings}
 * */
public class Local {

    public static final String LOCAL_DATA = "local_data";
    public static final String USER = "user";
    public static final String SETTINGS = "settings";

    /** 同步写入 SharedPreferences 并更新会话真源；阻塞写盘，主线程入口改用 {@link #saveUserAsync}。 */
    public static void saveUser(AccountResponse userModel) {
        if (userModel == null) {
            throw new IllegalArgumentException("saveUser: AccountResponse is null");
        }
        // Keep SharedPreferences write for legacy compatibility (user switching, database entities)
        String userString = Shaft.sGson.toJson(userModel, AccountResponse.class);
        SharedPreferences.Editor editor = Shaft.sPreferences.edit();
        editor.putString(USER, userString);
        if (!editor.commit()) {
            throw new IllegalStateException("saveUser: SharedPreferences commit failed");
        }
        // Update SessionManager as the single source of truth
        SessionManager.INSTANCE.postUpdateSession(userModel);
    }

    /**
     * 后台执行 {@link #saveUser}；{@code onComplete} / {@code onError} 在主线程回调。
     * 写盘成功才触发 {@code onComplete}，失败走 {@code onError}；
     * {@code onComplete} 自身异常只记录日志，不会转成 {@code onError}。
     */
    public static void saveUserAsync(AccountResponse userModel,
                                     @Nullable Runnable onComplete,
                                     @Nullable JavaAsync.Consumer<Throwable> onError) {
        runPersistenceAsync("saveUserAsync", () -> saveUser(userModel), onComplete, onError);
    }

    private static void runPersistenceAsync(String tag, Runnable work,
                                            @Nullable Runnable onComplete,
                                            @Nullable JavaAsync.Consumer<Throwable> onError) {
        JavaAsync.runDetached(
                () -> {
                    work.run();
                    return Boolean.TRUE;
                },
                ignored -> {
                    if (onComplete != null) {
                        try {
                            onComplete.run();
                        } catch (Throwable t) {
                            Timber.e(t, tag + ": onComplete failed");
                        }
                    }
                },
                throwable -> {
                    Timber.e(throwable, tag + " failed");
                    if (onError != null) {
                        try {
                            onError.accept(throwable);
                        } catch (Throwable t) {
                            Timber.e(t, tag + ": onError failed");
                        }
                    }
                }
        );
    }

    public static AccountResponse getUser() {
        String json = Shaft.sPreferences
                .getString(USER, "");
        return Shaft.sGson.fromJson(json, AccountResponse.class);
    }

    public static Settings getSettings() {
        String settingsString = Shaft.sPreferences.getString(SETTINGS, "");
        Shaft.awaitSettingsWarm();
        Settings settings = Shaft.sGson.fromJson(settingsString, Settings.class);
        if (settings != null) {
            Settings.migrateLegacyDoubleTapZoom(settings);
            Settings.migrateLegacyLongPressBehavior(settings);
            Settings.migrateLegacyDownloadToasts(settings);
        }
        return settings == null ? new Settings() : settings;
    }

    public static void setSettings(Settings settings) {
        if (settings != null) {
            Settings.migrateLegacyDoubleTapZoom(settings);
            Settings.migrateLegacyLongPressBehavior(settings);
            Settings.migrateLegacyDownloadToasts(settings);
        }
        String settingsGson = Shaft.sGson.toJson(settings);
        SharedPreferences.Editor editor = Shaft.sPreferences.edit();
        editor.putString(SETTINGS, settingsGson);
        editor.apply();
        Settings previous = Shaft.sSettings;
        Shaft.sSettings = settings;
        Shaft.applyHapticSettings(settings);
        if (previous != settings && settings != null && (previous == null
                || previous.isUseSecureDns() != settings.isUseSecureDns()
                || !DohEndpointConfig.getActiveUrls(previous).equals(DohEndpointConfig.getActiveUrls(settings)))) {
            HttpDns.invalidate();
        }
        ceui.pixiv.sync.CloudSyncAccess.notifyCloudSyncChanged(
                Shaft.getContext(),
                ceui.pixiv.sync.SyncCollections.PREFERENCES
        );
        ceui.pixiv.sync.CloudSyncAccess.notifyCloudSyncChanged(
                Shaft.getContext(),
                ceui.pixiv.sync.SyncCollections.MUTES
        );
    }

    /**
     * Persist a fully-logged-in user across the three stores, keeping them consistent:
     *  - SharedPreferences + SessionManager (via {@link #saveUser(AccountResponse)}) are the
     *    single source of truth for the login state;
     *  - the Room row is the account-switcher list (an account missing from it only
     *    affects switching, never the login state itself).
     *
     * <p>Blocking: it writes SharedPreferences and inserts a Room row on the calling thread;
     * callers must run it on IO (main-thread flows use {@link #persistLoggedInUserAsync}).
     *
     * <p>Invalid input ({@code userModel == null} or no user) throws
     * {@link IllegalArgumentException}.
     *
     * <p>Failure semantics: if {@link #saveUser(AccountResponse)} fails (including
     * SharedPreferences commit returning false) the exception propagates and the login is not
     * established; if only the Room insert fails the user is still logged in and the failure is
     * logged and treated as non-fatal.
     */
    public static void persistLoggedInUser(AccountResponse userModel) {
        if (userModel == null || userModel.getUser() == null) {
            throw new IllegalArgumentException("persistLoggedInUser: AccountResponse has no user");
        }
        userModel.getUser().set_login(true);
        saveUser(userModel); // internally calls SessionManager.postUpdateSession (single source of truth)
        try {
            UserEntity entity = new UserEntity();
            entity.setLoginTime(System.currentTimeMillis());
            entity.setUserID(userModel.getUser().getId());
            entity.setUserGson(Shaft.sGson.toJson(getUser()));
            AppDatabase.getAppDatabase(Shaft.getContext()).downloadDao().insertUser(entity);
        } catch (Exception e) {
            Timber.w(e, "persistLoggedInUser: account row insert failed");
        }
    }

    /**
     * 后台执行 {@link #persistLoggedInUser}；{@code onComplete} / {@code onError} 在主线程回调。
     * {@code onComplete} 表示登录态（SharedPreferences + SessionManager）已写完，可安全跳转 / 重启；
     * Room 账号行失败按 {@link #persistLoggedInUser} 语义只记日志，不阻断 {@code onComplete}。
     * 无效 user 或 saveUser 失败走 {@code onError}，不调用 {@code onComplete}；
     * {@code onComplete} 自身异常只记录日志，不会转成 {@code onError}。
     */
    public static void persistLoggedInUserAsync(AccountResponse userModel,
                                                @Nullable Runnable onComplete,
                                                @Nullable JavaAsync.Consumer<Throwable> onError) {
        runPersistenceAsync(
                "persistLoggedInUserAsync",
                () -> persistLoggedInUser(userModel),
                onComplete,
                onError
        );
    }

    /**
     * 把会话里刷新过的那份 user 写回账号表，**保留原来的入库时间**。
     *
     * <p>账号表这一行是「登录那一刻」冻下来的快照：pixiv 的 OAuth 登录响应里
     * profile_image_urls 只有三张默认占位图（真实头像得走 user/detail 才拿得到），
     * 快照冻下之后账号管理页就一直画占位图 —— 而侧边栏读的是会话、由前台静默同步持续刷新，
     * 两份数据源一旧一新。会话每次拿到新鲜资料就顺手把这一行刷一遍，快照才追得上会话。
     *
     * <p>只更新已存在的行，不凭空插入：表里没有它，说明这个号没在本机登录过（或刚被删掉），
     * 该不该出现在账号列表里是账号管理的事，不该由一次后台刷新决定。
     *
     * <p>值没变就不落盘：这条路径每次回前台都会走一遍，无变化还写会把 WAL 白白撑大。
     * 必须在 IO 线程调用。
     */
    public static void refreshStoredUser(AccountResponse account) {
        if (account == null || account.getUser() == null) return;
        long uid = account.getUser().getId();
        if (uid <= 0L) return;
        DownloadDao dao = AppDatabase.getAppDatabase(Shaft.getContext()).downloadDao();
        UserEntity existing = dao.getUserByUid(uid);
        if (existing == null) return;
        String next = Shaft.sGson.toJson(account);
        if (next.equals(existing.getUserGson())) return;
        existing.setUserGson(next);
        // REPLACE 按主键 userID 覆盖，loginTime 原样带回去，不刷新「登录于」那一行。
        dao.insertUser(existing);
    }
}
