package com.timevault.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.net.Uri;
import androidx.activity.result.ActivityResult;
import androidx.documentfile.provider.DocumentFile;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@CapacitorPlugin(name = "TVFolder")
public class TVFolderPlugin extends Plugin {

  private static final Pattern DAY_PATTERN = Pattern.compile("^timevault_(\\d{4}-\\d{2}-\\d{2})_.*\\.json$");

  private SharedPreferences prefs() {
    return getContext().getSharedPreferences("tvfolder", Context.MODE_PRIVATE);
  }

  private int slotOf(PluginCall c) {
    Integer v = c.getInt("slot", 1);
    return (v != null && v == 2) ? 2 : 1;
  }

  private String key(int slot) {
    return slot == 2 ? "uri2" : "uri";
  }

  private DocumentFile root(int slot) {
    String u = prefs().getString(key(slot), null);
    if (u == null || u.isEmpty()) return null;
    Uri uri = Uri.parse(u);
    boolean ok = false;
    for (UriPermission p : getContext().getContentResolver().getPersistedUriPermissions()) {
      if (p.getUri().equals(uri) && p.isWritePermission()) {
        ok = true;
        break;
      }
    }
    if (!ok) return null;
    DocumentFile d = DocumentFile.fromTreeUri(getContext(), uri);
    return (d != null && d.exists() && d.canWrite()) ? d : null;
  }

  private JSObject info(int slot) {
    JSObject o = new JSObject();
    DocumentFile d = root(slot);
    if (d == null) {
      o.put("ok", false);
    } else {
      o.put("ok", true);
      o.put("name", d.getName() == null ? "" : d.getName());
      o.put("auth", d.getUri().getAuthority());
    }
    return o;
  }

  private List<DocumentFile> files(DocumentFile d) {
    List<DocumentFile> l = new ArrayList<>();
    DocumentFile[] children = d.listFiles();
    if (children == null) return l;
    for (DocumentFile f : children) {
      String n = f.getName();
      if (f.isFile() && n != null && n.startsWith("timevault_") && n.endsWith(".json")) {
        l.add(f);
      }
    }
    Collections.sort(l, (a, b) -> {
      String na = a.getName() == null ? "" : a.getName();
      String nb = b.getName() == null ? "" : b.getName();
      return nb.compareTo(na);
    });
    return l;
  }

  private String dayOf(String name) {
    if (name == null) return null;
    Matcher m = DAY_PATTERN.matcher(name);
    return m.matches() ? m.group(1) : null;
  }

  /**
   * Smart retention: keep `keepRecent` newest backups plus 1 latest backup per distinct older day
   * up to `keepDaily` days.
   */
  private void pruneSmart(DocumentFile d, int keepRecent, int keepDaily) {
    List<DocumentFile> fl = files(d);
    if (fl.size() <= keepRecent) return;

    Set<String> keepNames = new HashSet<>();
    Set<String> seenDays = new HashSet<>();

    int recentLimit = Math.min(keepRecent, fl.size());
    for (int i = 0; i < recentLimit; i++) {
      String n = fl.get(i).getName();
      if (n != null) {
        keepNames.add(n);
        String day = dayOf(n);
        if (day != null) seenDays.add(day);
      }
    }

    int extraDays = 0;
    for (int i = recentLimit; i < fl.size(); i++) {
      String n = fl.get(i).getName();
      String day = dayOf(n);
      if (day != null && !seenDays.contains(day) && extraDays < keepDaily) {
        keepNames.add(n);
        seenDays.add(day);
        extraDays++;
      }
    }

    for (DocumentFile f : fl) {
      String n = f.getName();
      if (n == null || !keepNames.contains(n)) {
        try {
          f.delete();
        } catch (Exception ignored) {}
      }
    }
  }

  @PluginMethod
  public void status(PluginCall call) {
    call.resolve(info(slotOf(call)));
  }

  @PluginMethod
  public void pick(PluginCall call) {
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
    i.addFlags(
      Intent.FLAG_GRANT_READ_URI_PERMISSION |
      Intent.FLAG_GRANT_WRITE_URI_PERMISSION |
      Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION |
      Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
    );
    startActivityForResult(call, i, "pickResult");
  }

  @ActivityCallback
  private void pickResult(PluginCall call, ActivityResult result) {
    if (call == null) return;
    if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
      call.reject("cancel");
      return;
    }
    Uri uri = result.getData().getData();
    try {
      getContext()
        .getContentResolver()
        .takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
      int slot = slotOf(call);
      prefs().edit().putString(key(slot), uri.toString()).apply();
      call.resolve(info(slot));
    } catch (Exception e) {
      call.reject("perm: " + e.getMessage());
    }
  }

  @PluginMethod
  public void write(PluginCall call) {
    String name = call.getString("name");
    String data = call.getString("data");
    Integer keepObj = call.getInt("keep", 15);
    Integer recentObj = call.getInt("keepRecent");
    Integer dailyObj = call.getInt("keepDaily");

    int keep = keepObj == null ? 15 : Math.max(1, keepObj);
    int keepRecent = recentObj == null ? Math.min(10, keep) : Math.max(1, recentObj);
    int keepDaily = dailyObj == null ? Math.max(0, keep - keepRecent) : Math.max(0, dailyObj);

    DocumentFile d = root(slotOf(call));
    if (d == null || name == null || data == null) {
      call.reject("nofolder");
      return;
    }

    DocumentFile created = null;
    try {
      created = d.createFile("application/json", name);
      if (created == null) {
        call.reject("create");
        return;
      }
      byte[] bytes = data.getBytes("UTF-8");
      try (OutputStream os = getContext().getContentResolver().openOutputStream(created.getUri(), "w")) {
        if (os == null) throw new IOException("null output stream");
        os.write(bytes);
        os.flush();
      }
      pruneSmart(d, keepRecent, keepDaily);
      JSObject o = new JSObject();
      o.put("name", created.getName());
      call.resolve(o);
    } catch (Exception e) {
      // Remove orphan 0-byte or partially written file on failure
      if (created != null) {
        try {
          created.delete();
        } catch (Exception ignored) {}
      }
      call.reject("write: " + e.getMessage());
    }
  }

  @PluginMethod
  public void list(PluginCall call) {
    DocumentFile d = root(slotOf(call));
    if (d == null) {
      call.reject("nofolder");
      return;
    }
    JSArray arr = new JSArray();
    for (DocumentFile f : files(d)) {
      JSObject o = new JSObject();
      o.put("name", f.getName());
      o.put("uri", f.getUri().toString());
      arr.put(o);
    }
    JSObject r = new JSObject();
    r.put("files", arr);
    call.resolve(r);
  }

  @PluginMethod
  public void read(PluginCall call) {
    String u = call.getString("uri");
    DocumentFile d = root(slotOf(call));
    if (d == null || u == null || u.isEmpty()) {
      call.reject("uri");
      return;
    }

    // Verify requested URI belongs to an actual backup file inside the authorized folder
    DocumentFile target = null;
    for (DocumentFile f : files(d)) {
      if (u.equals(f.getUri().toString())) {
        target = f;
        break;
      }
    }
    if (target == null) {
      call.reject("uri");
      return;
    }

    try (InputStream is = getContext().getContentResolver().openInputStream(target.getUri());
         ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
      if (is == null) {
        call.reject("read: null input stream");
        return;
      }
      byte[] b = new byte[8192];
      int n;
      while ((n = is.read(b)) > 0) bo.write(b, 0, n);
      JSObject r = new JSObject();
      r.put("data", bo.toString("UTF-8"));
      call.resolve(r);
    } catch (Exception e) {
      call.reject("read: " + e.getMessage());
    }
  }

  @PluginMethod
  public void delete(PluginCall call) {
    String u = call.getString("uri");
    DocumentFile d = root(slotOf(call));
    if (d == null || u == null || u.isEmpty()) {
      call.reject("uri");
      return;
    }
    for (DocumentFile f : files(d)) {
      if (u.equals(f.getUri().toString())) {
        boolean ok = f.delete();
        JSObject r = new JSObject();
        r.put("ok", ok);
        call.resolve(r);
        return;
      }
    }
    call.reject("notfound");
  }
}
