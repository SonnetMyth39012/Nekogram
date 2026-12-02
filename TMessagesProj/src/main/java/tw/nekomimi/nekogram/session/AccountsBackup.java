package tw.nekomimi.nekogram.session;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.text.InputType;
import android.text.TextUtils;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.SRPHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.TwoStepVerificationActivity;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import tw.nekomimi.nekogram.passkey.QrEncryption;

/**
 * Export all logged-in accounts into a single password-encrypted file and
 * import them back without verification codes.
 *
 * File format (before encryption):
 *   magic "NKBK" | version byte (1) | int account count |
 *   per account: long userId | int session length | Pyrogram session bytes
 * The whole payload is encrypted with AES-GCM + PBKDF2 (QrEncryption),
 * exactly like the existing session QR codes.
 */
public class AccountsBackup {

    public static final int REQUEST_EXPORT_FILE = 4815;
    public static final int REQUEST_IMPORT_FILE = 4816;

    private static final byte[] MAGIC = {'N', 'K', 'B', 'K'};
    private static final int VERSION = 1;
    public static final String FILE_NAME = "nekogram-accounts.nkbak";

    private static byte[] pendingExportBytes;
    private static int pendingExportCount;
    private static int pendingExportFailed;

    private static class ExportEntry {
        final long userId;
        final byte[] sessionData;

        ExportEntry(long userId, byte[] sessionData) {
            this.userId = userId;
            this.sessionData = sessionData;
        }
    }

    private static class ExportResult {
        byte[] payload;
        int exported;
        int failed;
    }

    public interface ImportLoginCallback {
        void onLoginAuthorization(TLRPC.TL_auth_authorization auth);

        void onLoginPasswordNeeded();

        void onImportFinished(int imported, int skipped, int failed);
    }

    // region Export

    public static void startExport(BaseFragment fragment) {
        var context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        var accounts = new ArrayList<Integer>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            var userConfig = UserConfig.getInstance(a);
            if (userConfig.isClientActivated() && userConfig.getCurrentUser() != null) {
                accounts.add(a);
            }
        }
        if (accounts.isEmpty()) {
            showMessage(fragment, LocaleController.getString(R.string.NoAccountsToExport));
            return;
        }
        var editText = passwordField(context, LocaleController.getString(R.string.AccountsBackupPassword));
        var builder = new AlertDialog.Builder(context);
        builder.setTitle(LocaleController.getString(R.string.ExportAccountsFile));
        builder.setMessage(LocaleController.formatString(R.string.AccountsToExportCount, accounts.size()));
        builder.setView(wrapField(context, editText));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.setPositiveButton(LocaleController.getString(R.string.OK), (dialog, which) -> {
            var password = editText.getText().toString();
            if (password.length() < 8) {
                showMessage(fragment, LocaleController.getString(R.string.AccountsBackupPassword));
                return;
            }
            Utilities.globalQueue.postRunnable(() -> {
                try {
                    var result = buildPayload(accounts);
                    pendingExportBytes = QrEncryption.encrypt(result.payload, password.getBytes(StandardCharsets.UTF_8));
                    pendingExportCount = result.exported;
                    pendingExportFailed = result.failed;
                    AndroidUtilities.runOnUIThread(() -> {
                        try {
                            var intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                            intent.addCategory(Intent.CATEGORY_OPENABLE);
                            intent.setType("application/octet-stream");
                            intent.putExtra(Intent.EXTRA_TITLE, FILE_NAME);
                            fragment.startActivityForResult(intent, REQUEST_EXPORT_FILE);
                        } catch (Exception e) {
                            FileLog.e(e);
                            pendingExportBytes = null;
                        }
                    });
                } catch (Exception e) {
                    FileLog.e(e);
                    AndroidUtilities.runOnUIThread(() ->
                            showMessage(fragment, LocaleController.getString(R.string.NoAccountsExported)));
                }
            });
        });
        fragment.showDialog(builder.create());
    }

    private static ExportResult buildPayload(List<Integer> accounts) throws Exception {
        var entries = new ArrayList<ExportEntry>();
        var failed = 0;
        for (int account : accounts) {
            try {
                var sessionData = SessionQr.exportSessionData(account);
                entries.add(new ExportEntry(UserConfig.getInstance(account).clientUserId, sessionData));
            } catch (Exception e) {
                // One unreadable account must not kill the whole backup:
                // skip it, keep the others, and report it in the result.
                FileLog.e(e);
                failed++;
            }
        }
        if (entries.isEmpty()) {
            throw new IllegalStateException("no account could be exported");
        }
        var bos = new ByteArrayOutputStream();
        var out = new DataOutputStream(bos);
        out.write(MAGIC);
        out.writeByte(VERSION);
        out.writeInt(entries.size());
        for (var entry : entries) {
            out.writeLong(entry.userId);
            out.writeInt(entry.sessionData.length);
            out.write(entry.sessionData);
        }
        out.flush();
        var result = new ExportResult();
        result.payload = bos.toByteArray();
        result.exported = entries.size();
        result.failed = failed;
        return result;
    }

    // endregion

    // region Import

    public static void startImport(BaseFragment fragment) {
        try {
            var intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            fragment.startActivityForResult(intent, REQUEST_IMPORT_FILE);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static boolean handleActivityResult(BaseFragment fragment, int requestCode, int resultCode, Intent data, ImportLoginCallback loginCallback) {
        if (requestCode == REQUEST_EXPORT_FILE) {
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null && pendingExportBytes != null) {
                var uri = data.getData();
                var bytes = pendingExportBytes;
                var exportedCount = pendingExportCount;
                var exportFailed = pendingExportFailed;
                Utilities.globalQueue.postRunnable(() -> {
                    var ok = false;
                    try (var os = fragment.getParentActivity().getContentResolver().openOutputStream(uri)) {
                        if (os != null) {
                            os.write(bytes);
                            os.flush();
                            ok = true;
                        }
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                    var success = ok;
                    AndroidUtilities.runOnUIThread(() -> showMessage(fragment,
                            success
                                    ? LocaleController.formatString(R.string.AccountsExportedResult, exportedCount, exportFailed)
                                    : LocaleController.getString(R.string.InvalidAccountsBackupFile)));
                });
            }
            pendingExportBytes = null;
            pendingExportCount = 0;
            pendingExportFailed = 0;
            return true;
        }
        if (requestCode == REQUEST_IMPORT_FILE) {
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                readAndImport(fragment, data.getData(), loginCallback);
            } else if (loginCallback != null) {
                loginCallback.onImportFinished(0, 0, 0);
            }
            return true;
        }
        return false;
    }

    private static void readAndImport(BaseFragment fragment, Uri uri, ImportLoginCallback loginCallback) {
        var context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            byte[] encrypted;
            try (InputStream is = context.getContentResolver().openInputStream(uri)) {
                if (is == null) {
                    throw new IllegalStateException("cannot open file");
                }
                var bos = new ByteArrayOutputStream();
                var buffer = new byte[8192];
                int len;
                while ((len = is.read(buffer)) != -1) {
                    bos.write(buffer, 0, len);
                }
                encrypted = bos.toByteArray();
            } catch (Exception e) {
                FileLog.e(e);
                AndroidUtilities.runOnUIThread(() -> {
                    showMessage(fragment, LocaleController.getString(R.string.InvalidAccountsBackupFile));
                    if (loginCallback != null) {
                        loginCallback.onImportFinished(0, 0, 1);
                    }
                });
                return;
            }
            AndroidUtilities.runOnUIThread(() -> askPasswordAndImport(fragment, encrypted, loginCallback));
        });
    }

    private static void askPasswordAndImport(BaseFragment fragment, byte[] encrypted, ImportLoginCallback loginCallback) {
        var context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        var editText = passwordField(context, LocaleController.getString(R.string.AccountsBackupEnterPassword));
        var builder = new AlertDialog.Builder(context);
        builder.setTitle(LocaleController.getString(R.string.ImportAccountsFile));
        builder.setView(wrapField(context, editText));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), (dialog, which) -> {
            if (loginCallback != null) {
                loginCallback.onImportFinished(0, 0, 0);
            }
        });
        builder.setPositiveButton(LocaleController.getString(R.string.OK), (dialog, which) -> {
            var password = editText.getText().toString();
            Utilities.globalQueue.postRunnable(() -> {
                byte[] plain;
                try {
                    plain = QrEncryption.decrypt(encrypted, password.getBytes(StandardCharsets.UTF_8));
                } catch (Exception e) {
                    FileLog.e(e);
                    AndroidUtilities.runOnUIThread(() -> {
                        showStageError(fragment, LocaleController.getString(R.string.BackupDecryptFailed));
                        if (loginCallback != null) {
                            loginCallback.onImportFinished(0, 0, 1);
                        }
                    });
                    return;
                }
                List<SessionQr.Session> sessions;
                try {
                    sessions = parsePayload(plain);
                } catch (Exception e) {
                    FileLog.e(e);
                    AndroidUtilities.runOnUIThread(() -> {
                        showStageError(fragment, LocaleController.getString(R.string.BackupParseFailed));
                        if (loginCallback != null) {
                            loginCallback.onImportFinished(0, 0, 1);
                        }
                    });
                    return;
                }
                AndroidUtilities.runOnUIThread(() -> importSessions(fragment, sessions, loginCallback));
            });
        });
        fragment.showDialog(builder.create());
    }

    private static List<SessionQr.Session> parsePayload(byte[] plain) throws Exception {
        var in = new DataInputStream(new ByteArrayInputStream(plain));
        var magic = new byte[4];
        in.readFully(magic);
        for (int i = 0; i < 4; i++) {
            if (magic[i] != MAGIC[i]) {
                throw new IllegalStateException("bad magic");
            }
        }
        var version = in.readByte();
        if (version != VERSION) {
            throw new IllegalStateException("bad version");
        }
        var count = in.readInt();
        if (count <= 0 || count > UserConfig.MAX_ACCOUNT_COUNT) {
            throw new IllegalStateException("bad count");
        }
        var sessions = new ArrayList<SessionQr.Session>();
        for (int i = 0; i < count; i++) {
            var userId = in.readLong();
            var len = in.readInt();
            if (len != PyrogramSession.SESSION_BYTE_LENGTH) {
                throw new IllegalStateException("bad session length");
            }
            var sessionData = new byte[len];
            in.readFully(sessionData);
            sessions.add(new SessionQr.Session(userId, sessionData, false));
        }
        return sessions;
    }

    private static void importSessions(BaseFragment fragment, List<SessionQr.Session> sessions, ImportLoginCallback loginCallback) {
        var fresh = new ArrayList<SessionQr.Session>();
        var skipped = 0;
        for (var session : sessions) {
            if (isAlreadyLoggedIn(session.userId)) {
                skipped++;
            } else {
                fresh.add(session);
            }
        }
        if (fresh.isEmpty()) {
            showMessage(fragment, LocaleController.formatString(R.string.AccountsImportedResult, 0, skipped, 0));
            if (loginCallback != null) {
                loginCallback.onImportFinished(0, skipped, 0);
            }
            return;
        }
        SessionQr.Session firstForLogin = null;
        List<SessionQr.Session> rest = fresh;
        if (loginCallback != null) {
            firstForLogin = fresh.get(0);
            rest = fresh.subList(1, fresh.size());
        }
        var progress = new AlertDialog(fragment.getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.showDelayed(300);
        var imported = new int[]{0};
        var failed = new int[]{0};
        var lastError = new String[]{null};
        var first = firstForLogin;
        var skippedFinal = skipped;
        importNext(fragment, rest, 0, imported, failed, lastError, () -> {
            if (first != null) {
                SessionQr.importSession(fragment.getParentActivity(), fragment.getCurrentAccount(), first, (auth, err) -> {
                    progress.dismiss();
                    if (auth instanceof TLRPC.TL_auth_authorization) {
                        loginCallback.onLoginAuthorization((TLRPC.TL_auth_authorization) auth);
                    } else if (err != null && err.contains("SESSION_PASSWORD_NEEDED")) {
                        loginCallback.onLoginPasswordNeeded();
                    } else {
                        failed[0]++;
                        if (err != null) {
                            lastError[0] = err;
                        }
                        showStageError(fragment, LocaleController.formatString(R.string.AccountsImportFailedDetail,
                                lastError[0] != null ? lastError[0] : "unknown error"));
                        loginCallback.onImportFinished(imported[0], skippedFinal, failed[0]);
                    }
                });
            } else {
                progress.dismiss();
                if (failed[0] > 0 && lastError[0] != null) {
                    showMessage(fragment, LocaleController.formatString(R.string.AccountsImportFailedDetail, lastError[0]));
                } else {
                    showMessage(fragment, LocaleController.formatString(R.string.AccountsImportedResult, imported[0], skippedFinal, failed[0]));
                }
            }
        });
    }

    private static void importNext(BaseFragment fragment, List<SessionQr.Session> sessions, int index, int[] imported, int[] failed, String[] lastError, Runnable done) {
        if (index >= sessions.size()) {
            done.run();
            return;
        }
        var session = sessions.get(index);
        var slot = findFreeSlot();
        if (slot < 0) {
            failed[0] += sessions.size() - index;
            lastError[0] = "no free account slot";
            done.run();
            return;
        }
        PyrogramSession.SessionData data;
        try {
            data = PyrogramSession.unpack(session.sessionData);
        } catch (Exception e) {
            FileLog.e(e);
            failed[0]++;
            lastError[0] = "bad session data";
            importNext(fragment, sessions, index + 1, imported, failed, lastError, done);
            return;
        }
        SessionQr.importAuthKey(slot, data.testMode(), data.dcId(), data.authKey(), (auth, err) -> {
            if (auth instanceof TLRPC.TL_auth_authorization && ((TLRPC.TL_auth_authorization) auth).user != null) {
                activateAccount(slot, ((TLRPC.TL_auth_authorization) auth).user);
                imported[0]++;
                importNext(fragment, sessions, index + 1, imported, failed, lastError, done);
            } else if ("SESSION_PASSWORD_NEEDED".equals(err)) {
                handleTwoStep(fragment, slot, session, imported, failed,
                        () -> importNext(fragment, sessions, index + 1, imported, failed, lastError, done));
            } else {
                failed[0]++;
                if (err != null) {
                    lastError[0] = err;
                }
                importNext(fragment, sessions, index + 1, imported, failed, lastError, done);
            }
        });
    }

    // region Two-step verification (cloud password) for imported accounts

    private interface PasswordParamsCallback {
        void onResult(TL_account.Password password, String error);
    }

    private static void fetchPasswordParams(int slot, PasswordParamsCallback callback) {
        var req = new TL_account.getPassword();
        ConnectionsManager.getInstance(slot).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (error == null && response instanceof TL_account.Password) {
                callback.onResult((TL_account.Password) response, null);
            } else {
                callback.onResult(null, error != null ? error.text : "unknown error");
            }
        }), ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagWithoutLogin);
    }

    private static void handleTwoStep(BaseFragment fragment, int slot, SessionQr.Session session, int[] imported, int[] failed, Runnable next) {
        fetchPasswordParams(slot, (password, error) -> {
            if (password == null || !TwoStepVerificationActivity.canHandleCurrentPassword(password, true)) {
                failed[0]++;
                next.run();
                return;
            }
            promptCloudPassword(fragment, slot, session, password, false, imported, failed, next);
        });
    }

    private static void promptCloudPassword(BaseFragment fragment, int slot, SessionQr.Session session, TL_account.Password passwordInfo, boolean wrongPassword, int[] imported, int[] failed, Runnable next) {
        var context = fragment.getParentActivity();
        if (context == null) {
            failed[0]++;
            next.run();
            return;
        }
        var message = LocaleController.formatString(R.string.AccountsBackupTwoStepMessage, String.valueOf(session.userId));
        if (wrongPassword) {
            message = LocaleController.getString(R.string.AccountsBackupWrongPassword) + "\n" + message;
        }
        if (!TextUtils.isEmpty(passwordInfo.hint)) {
            message += "\n" + passwordInfo.hint;
        }
        var editText = passwordField(context, LocaleController.getString(R.string.EnterPassword));
        var container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(8), AndroidUtilities.dp(24), 0);
        var messageView = new TextView(context);
        messageView.setText(message);
        messageView.setTextSize(14);
        container.addView(messageView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        container.addView(editText, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        var builder = new AlertDialog.Builder(context);
        builder.setTitle(LocaleController.getString(R.string.TwoStepVerification));
        builder.setView(container);
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), (dialog, which) -> {
            failed[0]++;
            next.run();
        });
        builder.setPositiveButton(LocaleController.getString(R.string.OK), (dialog, which) -> {
            var entered = editText.getText().toString();
            if (entered.isEmpty()) {
                promptCloudPassword(fragment, slot, session, passwordInfo, true, imported, failed, next);
                return;
            }
            verifyCloudPassword(fragment, slot, session, passwordInfo, entered, false, imported, failed, next);
        });
        fragment.showDialog(builder.create());
    }

    private static void verifyCloudPassword(BaseFragment fragment, int slot, SessionQr.Session session, TL_account.Password passwordInfo, String entered, boolean retriedSrp, int[] imported, int[] failed, Runnable next) {
        Utilities.globalQueue.postRunnable(() -> {
            TLRPC.TL_inputCheckPasswordSRP srp = null;
            if (passwordInfo.current_algo instanceof TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow) {
                var algo = (TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow) passwordInfo.current_algo;
                var xBytes = SRPHelper.getX(AndroidUtilities.getStringBytes(entered), algo);
                if (xBytes != null) {
                    srp = SRPHelper.startCheck(xBytes, passwordInfo.srp_id, passwordInfo.srp_B, algo);
                }
            }
            if (srp == null) {
                AndroidUtilities.runOnUIThread(() ->
                        promptCloudPassword(fragment, slot, session, passwordInfo, true, imported, failed, next));
                return;
            }
            var req = new TLRPC.TL_auth_checkPassword();
            req.password = srp;
            ConnectionsManager.getInstance(slot).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (error == null && response instanceof TLRPC.TL_auth_authorization) {
                    var auth = (TLRPC.TL_auth_authorization) response;
                    if (auth.user != null) {
                        activateAccount(slot, auth.user);
                        imported[0]++;
                        next.run();
                        return;
                    }
                }
                if (error != null && "PASSWORD_HASH_INVALID".equals(error.text)) {
                    promptCloudPassword(fragment, slot, session, passwordInfo, true, imported, failed, next);
                } else if (error != null && "SRP_ID_INVALID".equals(error.text) && !retriedSrp) {
                    fetchPasswordParams(slot, (fresh, fetchError) -> {
                        if (fresh == null) {
                            failed[0]++;
                            next.run();
                            return;
                        }
                        verifyCloudPassword(fragment, slot, session, fresh, entered, true, imported, failed, next);
                    });
                } else {
                    failed[0]++;
                    next.run();
                }
            }), ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagWithoutLogin);
        });
    }

    // endregion

    private static void activateAccount(int account, TLRPC.User user) {
        ConnectionsManager.getInstance(account).setUserId(user.id);
        UserConfig.getInstance(account).clearConfig();
        UserConfig.getInstance(account).setCurrentUser(user);
        UserConfig.getInstance(account).saveConfig(true);
        MessagesStorage.getInstance(account).cleanup(true);
        var users = new ArrayList<TLRPC.User>();
        users.add(user);
        MessagesStorage.getInstance(account).putUsersAndChats(users, null, true, true);
        MessagesController.getInstance(account).putUser(user, false);
        ContactsController.getInstance(account).checkAppAccount();
        MessagesController.getInstance(account).checkPromoInfo(true);
        ConnectionsManager.getInstance(account).updateDcSettings();
        MessagesController.getInstance(account).loadAppConfig();
    }

    private static boolean isAlreadyLoggedIn(long userId) {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            var userConfig = UserConfig.getInstance(a);
            if (userConfig.isClientActivated() && userConfig.getClientUserId() == userId) {
                return true;
            }
        }
        return false;
    }

    private static int findFreeSlot() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!UserConfig.getInstance(a).isClientActivated()) {
                return a;
            }
        }
        return -1;
    }

    // endregion

    // region UI helpers

    private static EditText passwordField(android.content.Context context, String hint) {
        var editText = new EditText(context);
        editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        editText.setHint(hint);
        editText.setSingleLine(true);
        return editText;
    }

    private static FrameLayout wrapField(android.content.Context context, EditText editText) {
        var container = new FrameLayout(context);
        container.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(8), AndroidUtilities.dp(24), 0);
        container.addView(editText, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        return container;
    }

    // Stage failures are shown as a bulletin that stays up for DURATION_PROLONG
    // (5s) so the exact wording can be read / screenshotted; falls back to a
    // dialog if the bulletin cannot be shown.
    private static void showStageError(BaseFragment fragment, String message) {
        try {
            var bulletin = BulletinFactory.of(fragment).createErrorBulletin(message);
            bulletin.setDuration(Bulletin.DURATION_PROLONG);
            bulletin.show();
        } catch (Exception e) {
            FileLog.e(e);
            showMessage(fragment, message);
        }
    }

    private static void showMessage(BaseFragment fragment, String message) {
        var context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        var builder = new AlertDialog.Builder(context);
        builder.setTitle(LocaleController.getString(R.string.AppName));
        builder.setMessage(message);
        builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
        fragment.showDialog(builder.create());
    }

    // endregion
}
