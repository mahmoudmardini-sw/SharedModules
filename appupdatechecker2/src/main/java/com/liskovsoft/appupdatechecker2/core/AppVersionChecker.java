package com.liskovsoft.appupdatechecker2.core;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager.NameNotFoundException;
import android.net.Uri;
import android.os.AsyncTask;

import androidx.annotation.Nullable;

import com.liskovsoft.appupdatechecker2.other.downloadmanager.DownloadManager;
import com.liskovsoft.appupdatechecker2.other.downloadmanager.DownloadManager.MyRequest;
import com.liskovsoft.sharedutils.helpers.DeviceHelpers;
import com.liskovsoft.sharedutils.locale.LocaleUtility;
import com.liskovsoft.sharedutils.mylogger.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map.Entry;
import java.util.TreeMap;

import com.liskovsoft.appupdatechecker2.utils.StreamUtils;

/**
 * A fairly simple non-Market app update checker. Give it a URL pointing to a JSON file,
 * and it will compare its version (from the manifest file) to the versions listed in the JSON.
 * If there are newer version(s), it will provide the changelog between the installed version
 * and the latest version. The updater checks against the versionCode, but displays the versionName.
 *
 * While you can create your own OnAppUpdateListener to listen for new updates, OnUpdateDialog is
 * a handy implementation that displays a Dialog with a bulleted list and a button to do the upgrade.
 *
 * The JSON format looks like this:
 * <pre>
 * {
 * "package": {
 * "downloadUrl": "http://locast.mit.edu/connects/lcc.apk"
 * },
 *
 * "1.4.3": {
 * "versionCode": 6,
 * "changelog": ["New automatic update checker", "Improved template interactions"]
 * "changelog_ru": ["Новая система проверки оьновлений", "Улучшенное взаимодействие шаблонов"]
 * },
 * "1.4.2": {
 * "versionCode": 5,
 * "changelog": ["fixed crash when saving cast"]
 * }
 * }
 * </pre>
 *
 * @author <a href="mailto:spomeroy@mit.edu">Steve Pomeroy</a>
 */
public class AppVersionChecker {
    private final static String TAG = AppVersionChecker.class.getSimpleName();
    private int mCurrentAppVersion;
    @Nullable
    private JSONObject mVersionInfo;
    private final Context mContext;
    private boolean mInProgress;
    private final AppVersionCheckerListener mListener;

    @SuppressWarnings("deprecation")
    public AppVersionChecker(Context context, AppVersionCheckerListener listener) {
        mContext = context;
        mListener = listener;

        try {
            mCurrentAppVersion = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionCode;
        } catch (final NameNotFoundException e) {
            String msg = "Cannot get version for self!";
            Log.e(TAG, msg);
            mListener.onCheckError(new IllegalStateException(msg));
        }
    }

    /**
     * Checks for updates regardless of when the last check happened or if checking for updates is enabled.<br/>
     * URL pointing to a JSON file with the update list <br/>
     * @param versionListUrls url array, tests url by access, first worked is used
     */
    public void checkForUpdates(Uri[] versionListUrls) {
        Log.d(TAG, "Checking for updates...");

        if (mInProgress) {
            Log.e(TAG, "Another update is running. Cancelling...");
            return;
        }

        if (versionListUrls == null || versionListUrls.length == 0) {
            Log.w(TAG, "Supplied url update list is null or empty");
        } else if (mJsonUpdateTask == null) {
            mListener.processDownloadUrls(versionListUrls);

            mJsonUpdateTask = new GetVersionJsonTask();
            mJsonUpdateTask.execute(versionListUrls);
        } else {
            String msg = "checkForUpdates() called while already checking for updates. Ignoring...";
            Log.e(TAG, msg);
            mListener.onCheckError(new IllegalStateException(msg));
        }
    }

    // why oh why is the JSON API so poorly integrated into java?
    @SuppressWarnings("unchecked")
    private void triggerFromJson(JSONObject jo) throws JSONException {
        // Two supported manifest layouts:
        // 1) Upstream multi-version schema: { "package": {...}, "32.99": { "versionCode": 2489, ... }, ... }
        // 2) Fork single-latest schema: { "package": {...}, "versionName": "32.99", "versionCode": 2489,
        //    "changelog": [...], "changelog_ar": [...], "downloadUrlList_arm64-v8a": [...] }
        // Some single-version manifests put the version fields inside the "package" object or
        // under a "versionName" object instead. Handle all of those tolerantly.
        final TreeMap<Integer, JSONObject> versionMap = new TreeMap<Integer, JSONObject>(new Comparator<Integer>() {
            public int compare(Integer object1, Integer object2) {
                return object2.compareTo(object1);
            }
        });

        final JSONObject packageInfo;
        if (jo.optJSONObject("package") != null) {
            packageInfo = jo.optJSONObject("package");
        } else {
            packageInfo = jo;
        }
        mVersionInfo = packageInfo;

        JSONObject flatVersion = null;

        for (final Iterator<String> i = jo.keys(); i.hasNext(); ) {
            final String key = i.next();
            final Object value = jo.opt(key);

            if ("package".equals(key)) {
                // Handled above. May also contain the flat single-version fields.
                if (value instanceof JSONObject && ((JSONObject) value).has("versionCode")) {
                    flatVersion = (JSONObject) value;
                }
                continue;
            }

            if (value instanceof JSONObject) {
                final JSONObject obj = (JSONObject) value;
                if ("versionName".equals(key) && obj.has("versionCode")) {
                    // { "versionName": { "versionCode": ..., "name": "32.99", ... } }
                    JSONObject info = new JSONObject(obj.toString());
                    if (!info.has("versionName")) {
                        String name = info.optString("name", null);
                        if (name == null || name.isEmpty()) {
                            name = info.optString("version", null);
                        }
                        info.put("versionName", name != null && !name.isEmpty()
                                ? name : String.valueOf(info.optInt("versionCode")));
                    }
                    versionMap.put(info.getInt("versionCode"), info);
                } else if (obj.has("versionCode")) {
                    JSONObject info = new JSONObject(obj.toString());
                    info.put("versionName", key);
                    versionMap.put(info.getInt("versionCode"), info);
                }
                // Other objects (e.g. metadata) are ignored.
            }
        }

        if (jo.has("versionCode") && !jo.isNull("versionCode")) {
            flatVersion = jo;
        }

        if (flatVersion != null && flatVersion != packageInfo) {
            // Only when the package object carried the version fields.
            JSONObject info = new JSONObject(flatVersion.toString());
            String name = getVersionName(flatVersion, jo, versionMap);
            info.put("versionName", name);
            versionMap.put(info.getInt("versionCode"), info);
        } else if (flatVersion != null && flatVersion == jo && jo.has("versionCode")) {
            JSONObject info = new JSONObject(jo.toString());
            String name = getVersionName(jo, jo, versionMap);
            info.put("versionName", name);
            versionMap.put(info.getInt("versionCode"), info);
        }

        if (versionMap.isEmpty()) {
            // Last chance: package object with versionCode.
            if (packageInfo != null && packageInfo.has("versionCode") && packageInfo != jo) {
                JSONObject info = new JSONObject(packageInfo.toString());
                String name = getVersionName(packageInfo, jo, versionMap);
                info.put("versionName", name);
                versionMap.put(info.getInt("versionCode"), info);
            }
        }

        if (versionMap.isEmpty()) {
            throw new JSONException("Update manifest contains no version information");
        }

        final int latestVersionNumber = versionMap.firstKey();
        final String latestVersionName = versionMap.get(latestVersionNumber).optString("versionName", String.valueOf(latestVersionNumber));

        final Uri[] downloadUrls = parseDownloadUrls(packageInfo, jo);

        if (downloadUrls == null || downloadUrls.length == 0) {
            throw new JSONException("Update manifest contains no download URL");
        }

        mListener.processDownloadUrls(downloadUrls);

        if (mCurrentAppVersion > latestVersionNumber) {
            Log.d(TAG, "We're newer than the latest published version (" + latestVersionName + "). Living in the future...");
            mListener.onChangelogReceived(true, latestVersionName, latestVersionNumber, null, downloadUrls);
            return;
        }

        if (mCurrentAppVersion == latestVersionNumber) {
            Log.d(TAG, "We're at the latest version (" + mCurrentAppVersion + ")");
            mListener.onChangelogReceived(true, latestVersionName, latestVersionNumber, null, downloadUrls);
            return;
        }

        // construct the changelog. Newest entries are at the top.
        final ArrayList<String> changelog = new ArrayList<String>();
        for (final Entry<Integer, JSONObject> version : versionMap.headMap(mCurrentAppVersion).entrySet()) {
            appendChangelog(version.getValue(), changelog);
        }

        mListener.onChangelogReceived(false, latestVersionName, latestVersionNumber, changelog, downloadUrls);
    }

    private String getVersionName(JSONObject versionInfo, JSONObject root, TreeMap<Integer, JSONObject> versionMap) {
        String name = null;

        Object raw = versionInfo.opt("versionName");
        if (raw instanceof String) {
            name = (String) raw;
        }

        if ((name == null || name.isEmpty()) && versionInfo != root) {
            raw = root.opt("versionName");
            if (raw instanceof String) {
                name = (String) raw;
            }
        }

        if ((name == null || name.isEmpty()) && versionInfo.has("packageName")) {
            // Not a version name; ignore.
        }

        if (name == null || name.isEmpty()) {
            name = String.valueOf(versionInfo.optInt("versionCode"));
        }

        return name;
    }

    private void appendChangelog(JSONObject versionInfo, List<String> changelog) {
        String lang = LocaleUtility.getCurrentLanguage(mContext);
        Object localized = lang != null ? versionInfo.opt("changelog_" + lang) : null;

        if (localized == null) {
            localized = versionInfo.opt("changelog");
        }

        if (localized instanceof JSONArray) {
            JSONArray array = (JSONArray) localized;
            for (int i = 0; i < array.length(); i++) {
                String line = array.optString(i, null);
                if (line != null && !line.isEmpty()) {
                    changelog.add(line);
                }
            }
        } else if (localized instanceof String) {
            String text = ((String) localized).trim();
            if (!text.isEmpty()) {
                for (String line : text.split("\\r?\\n")) {
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty()) {
                        changelog.add(trimmed);
                    }
                }
            }
        }
    }

    private Uri[] parseDownloadUrls(JSONObject packageInfo, JSONObject root) {
        String abi = DeviceHelpers.getPrimaryAbi();

        Uri[] urls = parseDownloadUrlsFrom(packageInfo, abi);
        if (urls == null || urls.length == 0) {
            urls = parseDownloadUrlsFrom(root, abi);
        }

        return urls != null ? urls : new Uri[]{};
    }

    private Uri[] parseDownloadUrlsFrom(JSONObject source, String abi) {
        if (source == null) {
            return null;
        }

        if (abi != null && !abi.isEmpty()) {
            Uri[] abiUrls = parseUrlField(source, "downloadUrlList_" + abi);
            if (abiUrls != null && abiUrls.length > 0) {
                return abiUrls;
            }
        }

        Uri[] universalUrls = parseUrlField(source, "downloadUrlList_universal");
        if (universalUrls != null && universalUrls.length > 0) {
            return universalUrls;
        }

        Uri[] listUrls = parseUrlField(source, "downloadUrlList");
        if (listUrls != null && listUrls.length > 0) {
            return listUrls;
        }

        Uri[] singleUrl = parseUrlField(source, "downloadUrl");
        if (singleUrl != null && singleUrl.length > 0) {
            return singleUrl;
        }

        return null;
    }

    private Uri[] parseUrlField(JSONObject source, String field) {
        Object value = source.opt(field);
        if (value == null || value == JSONObject.NULL) {
            return null;
        }

        if (value instanceof JSONArray) {
            return parse((JSONArray) value);
        }

        if (value instanceof String && !((String) value).isEmpty()) {
            return new Uri[]{Uri.parse((String) value)};
        }

        return null;
    }

    private Uri[] parse(JSONArray urls) {
        List<Uri> res = new ArrayList<>();
        for (int i = 0; i < urls.length(); i++) {
            Object value = urls.opt(i);
            String url = value instanceof String ? (String) value : null;

            if (url != null && !url.isEmpty()) {
                res.add(Uri.parse(url));
            }
        }
        return res.toArray(new Uri[] {});
    }

    private class VersionCheckException extends Exception {
        private static final long serialVersionUID = 397593559982487816L;

        public VersionCheckException(String msg) {
            super(msg);
        }
    }

    /**
     * Send off an intent to start the download of the app.
     */
    public void startUpgrade() {
        try {
            final Uri downloadUri = Uri.parse(mVersionInfo.getString("downloadUrl"));
            mContext.startActivity(new Intent(Intent.ACTION_VIEW, downloadUri));
        } catch (final JSONException e) {
            e.printStackTrace();
        }
    }

    private GetVersionJsonTask mJsonUpdateTask;

    private class GetVersionJsonTask extends AsyncTask<Uri[], Integer, JSONObject> {
        private Exception mLastException;

        @Override
        protected void onProgressUpdate(Integer... values) {
            Log.d(TAG, "update check progress: " + values[0]);
            super.onProgressUpdate(values);
        }

        @Override
        protected JSONObject doInBackground(Uri[]... params) {
            mInProgress = true;
            publishProgress(0);

            final Uri[] urls = params[0];
            JSONObject jo = null;

            publishProgress(50);

            for (Uri url : urls) {
                jo = getJSON(url);
                if (jo != null)
                    break;
            }

            return jo;
        }

        private JSONObject getJSON(Uri urlStr) {
            JSONObject jo = null;
            try {
                DownloadManager manager = new DownloadManager(mContext);
                MyRequest request = new MyRequest(urlStr);
                long reqId = manager.enqueue(request);

                InputStream content = manager.getStreamForDownloadedFile(reqId);
                jo = new JSONObject(StreamUtils.inputStreamToString(content));
            } catch (final Exception ex) {
                // IllegalStateException | IllegalArgumentException | JSONException | SocketTimeoutException |
                // SocketException | StreamResetException | SSLException | ProtocolException
                Log.e(TAG, ex.getMessage(), ex);
                mLastException = ex;
            } finally {
                publishProgress(100);
            }

            return jo;
        }

        @Override
        protected void onPostExecute(JSONObject result) {
            if (result != null) {
                try {
                    triggerFromJson(result);
                } catch (final JSONException e) {
                    String msg = "Error in JSON version file.";
                    Log.e(TAG, msg, e);
                    mListener.onCheckError(new IllegalStateException(msg));
                }
            } else {
                mListener.onCheckError(mLastException != null ? mLastException : new Exception("Unknown error. JSON content is null"));
            }

            mInProgress = false;
            mJsonUpdateTask = null;
        }
    }

    public boolean isInProgress() {
        return mInProgress;
    }
}
