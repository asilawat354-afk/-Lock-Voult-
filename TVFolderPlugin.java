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
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@CapacitorPlugin(name = "TVFolder")
public class TVFolderPlugin extends Plugin {

  private SharedPreferences prefs() {
    return getContext().getSharedPreferences("tvfolder", Context.MODE_PRIVATE);
  }

  private int slotOf(PluginCall c) {
    Integer v = c.getInt("slot", 1);
    return v == null ? 1 : v;
  }

  private String key(int slot) {
    return slot == 2 ? "uri2" : "uri";
  }

  private DocumentFile root(int slot) {
    String u = prefs().getString(key(slot), null);
    if (u == null) return null;
    Uri uri = Uri.parse(u);
    boolean ok = false;
    for (UriPermission p : getContext().getContentResolver().getPersistedUriPermissions()) {
      if (p.getUri().equals(uri) && p.isWritePermission()) ok = true;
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
    for (DocumentFile f : d.listFiles()) {
      String n = f.getName();
      if (f.isFile() && n != null && n.startsWith("timevault_") && n.endsWith(".json")) l.add(f);
    }
    Collections.sort(l, (a, b) -> b.getName().compareTo(a.getName()));
    return l;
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
    int keep = keepObj == null ? 15 : keepObj;
    DocumentFile d = root(slotOf(call));
    if (d == null || name == null || data == null) {
      call.reject("nofolder");
      return;
    }
    try {
      DocumentFile f = d.createFile("application/json", name);
      if (f == null) {
        call.reject("create");
        return;
      }
      try (OutputStream os = getContext().getContentResolver().openOutputStream(f.getUri(), "w")) {
        os.write(data.getBytes("UTF-8"));
      }
      List<DocumentFile> fl = files(d);
      for (int i = keep; i < fl.size(); i++) fl.get(i).delete();
      JSObject o = new JSObject();
      o.put("name", f.getName());
      call.resolve(o);
    } catch (Exception e) {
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
    String base = prefs().getString(key(slotOf(call)), "");
    if (u == null || !u.startsWith(base)) {
      call.reject("uri");
      return;
    }
    try (InputStream is = getContext().getContentResolver().openInputStream(Uri.parse(u)); ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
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
}
