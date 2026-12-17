package com.nekoalbum.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Embedded HTTP servers for Login/RemoteConfig/SDKConfig/Admin (:17810) and Notice (:17610).
 * Uses {@link MiniHttpServer} so the same code runs on desktop JVM and inside Android.
 */
public final class HttpServers {
    private HttpServers() {}

    public static MiniHttpServer startLoginServer(String bindHost, int loginPort, String advertiseHost,
                                                  int noticePort, int lobbyPort, AccountManager accounts) throws IOException {
        MiniHttpServer server = new MiniHttpServer(bindHost, loginPort);
        server.setHandler(ex -> handleLogin(ex, advertiseHost, loginPort, noticePort, lobbyPort, accounts));
        server.start();
        return server;
    }

    public static MiniHttpServer startNoticeServer(String bindHost, int noticePort) throws IOException {
        MiniHttpServer server = new MiniHttpServer(bindHost, noticePort);
        server.setHandler(HttpServers::handleNotice);
        server.start();
        return server;
    }

    private static byte[] readRequestBody(MiniHttpServer.Exchange ex) throws IOException {
        InputStream in = ex.getRequestBody();
        ByteArrayOutputStream bos = new ByteArrayOutputStream(256);
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private static void handleLogin(MiniHttpServer.Exchange ex, String advertiseHost, int loginPort,
                                    int noticePort, int lobbyPort, AccountManager accounts) throws IOException {
        byte[] reqBody = readRequestBody(ex);
        String path = ex.getRequestURI().toString();
        String rawPath = ex.getRequestURI().getPath();
        String pathL = path.toLowerCase();

        if ("/admin".equals(rawPath) || "/admin/".equals(rawPath)) {
            send(ex, "text/html; charset=utf-8", buildAdminHtml(accounts).getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("/admin/accounts".equals(rawPath)) {
            send(ex, "application/json; charset=utf-8",
                    JsonMini.stringify(accounts.listAccountsSnapshot(), true).getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("/admin/switch".equals(rawPath)) {
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            long id = parseLong(q.get("id"), accounts.getActiveAccountId());
            String tpl = q.getOrDefault("template", "fresh_new");
            accounts.switchAccount(id, tpl);
            send(ex, "application/json; charset=utf-8",
                    JsonMini.stringify(accounts.listAccountsSnapshot(), true).getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("/admin/create".equals(rawPath)) {
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            String tpl = q.getOrDefault("template", "fresh_new");
            String label = q.getOrDefault("label", "");
            boolean activate = !"0".equals(q.getOrDefault("activate", "1"));
            long newId = accounts.createAccount(tpl, label, activate);
            Map<String, Object> out = new LinkedHashMap<>(accounts.listAccountsSnapshot());
            out.put("created_account_id", newId);
            send(ex, "application/json; charset=utf-8",
                    JsonMini.stringify(out, true).getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("/admin/reset".equals(rawPath)) {
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            long id = parseLong(q.get("id"), accounts.getActiveAccountId());
            accounts.resetAccount(id);
            send(ex, "application/json; charset=utf-8",
                    JsonMini.stringify(accounts.listAccountsSnapshot(), true).getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("/local/login".equals(rawPath)) {
            handleAccountLogin(ex, reqBody, requestHost(ex, advertiseHost), lobbyPort, accounts);
            return;
        }

        String preview = new String(reqBody, 0, Math.min(reqBody.length, 300), StandardCharsets.UTF_8);
        System.out.printf("[HTTP-LOGIN] %s %s body=%s%n", ex.getRequestMethod(), path, preview);

        // Reply with the host the client actually used (10.0.2.2 for emulator, 127.0.0.1 via adb reverse,
        // or a LAN IP for real devices) so LobbyAddr/URLs are always reachable from that device.
        String clientHost = requestHost(ex, advertiseHost);

        if (pathL.contains("version") && (pathL.contains(".bin") || pathL.contains(".xml"))) {
            String xml = String.format(
                    "<version current=\"1.13.6.0\" loginURL=\"http://%s:%d\" noticeServerUrl=\"http://%s:%d/read_notice.py\" bugReportUrl=\"http://%s:%d/bugreport\" bugMaxLength=\"50000\" />",
                    clientHost, loginPort, clientHost, noticePort, clientHost, loginPort
            );
            send(ex, "application/xml; charset=utf-8", xml.getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (pathL.contains("sdkconfig")) {
            String xml = String.format("<SDKConfig SDKLoginURL=\"http://%s:%d/\" gameId=\"10001\" />", clientHost, loginPort);
            send(ex, "application/xml; charset=utf-8", xml.getBytes(StandardCharsets.UTF_8));
            return;
        }

        sendLoginResponse(ex, accounts.getActiveSave(), clientHost, lobbyPort, accounts);
    }

    private static String requestHost(MiniHttpServer.Exchange ex, String fallback) {
        String h = ex.getRequestHeaders().getFirst("Host");
        if (h == null || Compat.isBlank(h)) return fallback;
        h = h.trim();
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            if (end > 0) return h.substring(0, end + 1);
        }
        int colon = h.indexOf(':');
        if (colon > 0) h = h.substring(0, colon);
        return Compat.isBlank(h) ? fallback : h;
    }

    private static void handleAccountLogin(MiniHttpServer.Exchange ex, byte[] body, String advertiseHost,
                                           int lobbyPort, AccountManager accounts) throws IOException {
        try {
            if (!"POST".equals(ex.getRequestMethod())) throw new IllegalArgumentException("请使用 POST 登录");
            Object parsed = JsonMini.parse(new String(body, StandardCharsets.UTF_8));
            if (!(parsed instanceof Map<?, ?> request) || !(request.get("AccountName") instanceof String name)
                    || !(request.get("CreateAccount") instanceof Boolean create)) {
                throw new IllegalArgumentException("登录请求需包含账号名和创建选项");
            }
            System.out.printf("[HTTP-LOGIN] POST /local/login accountName=%s create=%s%n", name, create);
            LocalSave save = accounts.loginByName(name, create);
            sendLoginResponse(ex, save, advertiseHost, lobbyPort, accounts);
        } catch (IllegalArgumentException exn) {
            sendLoginError(ex, 1, exn.getMessage());
        } catch (UncheckedIOException exn) {
            System.err.println("[ACCOUNTS] Login persistence failed: " + exn.getMessage());
            sendLoginError(ex, 2, "账号保存失败，请检查服务端日志后重试");
        }
    }

    private static void sendLoginError(MiniHttpServer.Exchange ex, int code, String message) throws IOException {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("RetCode", code);
        err.put("Message", message);
        err.put("RetMsg", message);
        send(ex, "application/json; charset=utf-8",
                JsonMini.stringify(err, false).getBytes(StandardCharsets.UTF_8));
    }

    private static void sendLoginResponse(MiniHttpServer.Exchange ex, LocalSave save, String advertiseHost,
                                           int lobbyPort, AccountManager accounts) throws IOException {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("RetCode", 0);
        resp.put("AccountID", String.valueOf(save.getAccountId()));
        resp.put("AccountName", accounts.getAccountName(save.getAccountId()));
        resp.put("Token", "local_dev_token");
        resp.put("LobbyAddr", advertiseHost);
        resp.put("LobbyPort", lobbyPort);
        resp.put("Newbie", !save.getBoolean("role_created", true));
        send(ex, "application/json; charset=utf-8", JsonMini.stringify(resp, false).getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || Compat.isBlank(raw)) return map;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = Compat.urlDecode(pair.substring(0, eq));
                String v = Compat.urlDecode(pair.substring(eq + 1));
                map.put(k, v);
            }
        }
        return map;
    }

    private static long parseLong(String s, long def) {
        if (s == null || Compat.isBlank(s)) return def;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String buildAdminHtml(AccountManager accounts) {
        String snapJson = JsonMini.stringify(accounts.listAccountsSnapshot(), false);
        return """
                <!doctype html>
                <html lang="zh-CN">
                <head>
                  <meta charset="utf-8">
                  <title>猫灵相册离线账号切换面板</title>
                  <style>
                    body{font-family:system-ui,-apple-system,sans-serif;max-width:860px;margin:32px auto;padding:0 16px;background:#f7f8fa;color:#222}
                    h1{font-size:20px;margin-bottom:8px}
                    .bar{display:flex;gap:8px;margin:16px 0}
                    button{padding:6px 12px;border:1px solid #cbd5e1;border-radius:6px;background:#fff;cursor:pointer}
                    button.primary{background:#2563eb;color:#fff;border-color:#2563eb}
                    button.danger{color:#b91c1c;border-color:#fca5a5}
                    table{width:100%;border-collapse:collapse;background:#fff;border-radius:8px;overflow:hidden;box-shadow:0 1px 3px rgba(0,0,0,.08)}
                    th,td{padding:10px 12px;border-bottom:1px solid #e5e7eb;text-align:left;font-size:14px}
                    .badge{padding:2px 8px;border-radius:999px;font-size:12px;background:#e2e8f0}
                    .badge.active{background:#dcfce7;color:#166534;font-weight:600}
                    input{padding:6px 10px;border:1px solid #cbd5e1;border-radius:6px;min-width:200px}
                    #msg{font-size:13px;min-height:18px;margin-bottom:10px;color:#b91c1c}
                    #msg.ok{color:#166534}
                  </style>
                </head>
                <body>
                  <h1>猫灵相册离线服务端 · 账号与存档管理</h1>
                  <div class="bar">
                    <input id="accName" placeholder="输入新账号名（1-32 位中英文/数字/_/-/.）" maxlength="32">
                    <button class="primary" onclick="nameLogin(false)">账号名登录</button>
                    <button onclick="nameLogin(true)">创建新账号并登录</button>
                  </div>
                  <div id="msg"></div>
                  <div class="bar">
                    <button class="primary" onclick="createAcc('fresh_new')">+ 新建纯净新号 (fresh_new)</button>
                    <button onclick="createAcc('full_test')">+ 新建满图鉴号 (full_test)</button>
                    <button onclick="refresh()">刷新</button>
                  </div>
                  <div id="tbl"></div>
                  <script>
                    let data = """ + snapJson + """
                    ;
                    function esc(v){ return String(v==null?'':v).replace(/[&<>"']/g, s=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[s])); }
                    function render(d){
                      let html = '<table><tr><th>账号ID</th><th>账号名</th><th>标签</th><th>模板</th><th>昵称/等级</th><th>猫灵/功能</th><th>状态</th><th>操作</th></tr>';
                      for(const a of d.accounts){
                        html += `<tr>
                          <td><b>${esc(a.account_id)}</b></td>
                          <td>${esc(a.account_name||a.account_id)}</td>
                          <td>${esc(a.label||'')}</td>
                          <td>${esc(a.template)}</td>
                          <td>${esc(a.player_name||'(未创角)')} / Lv.${esc(a.level)}</td>
                          <td>${esc(a.neko_count)} 只 / ${esc(a.func_count)} 项</td>
                          <td>${a.active?'<span class="badge active">当前激活</span>':'<span class="badge">备用</span>'}</td>
                          <td>
                            ${a.active?'':`<button class="primary" onclick="sw(${a.account_id})">切换</button>`}
                            <button class="danger" onclick="rst(${a.account_id})">重置</button>
                          </td>
                        </tr>`;
                      }
                      html += '</table>';
                      document.getElementById('tbl').innerHTML = html;
                    }
                    async function nameLogin(create){
                      const msg = document.getElementById('msg');
                      const name = document.getElementById('accName').value;
                      const r = await fetch('/local/login', {
                        method: 'POST',
                        headers: {'Content-Type':'application/json'},
                        body: JSON.stringify({AccountName: name, CreateAccount: create})
                      });
                      const res = await r.json();
                      if(res.RetCode !== 0){
                        msg.className = '';
                        msg.textContent = res.Message || res.RetMsg || '登录失败';
                        return;
                      }
                      msg.className = 'ok';
                      msg.textContent = (create?'已创建并切换账号：':'已登录切换账号：') + (res.AccountName||res.AccountID) + ' (ID: ' + res.AccountID + ')';
                      await refresh();
                    }
                    async function sw(id){ const r = await fetch('/admin/switch?id='+id); data = await r.json(); render(data); }
                    async function rst(id){ if(!confirm('确认重置账号 '+id+'？')) return; const r = await fetch('/admin/reset?id='+id); data = await r.json(); render(data); }
                    async function createAcc(tpl){ const r = await fetch('/admin/create?template='+tpl+'&activate=1'); data = await r.json(); render(data); }
                    async function refresh(){ const r = await fetch('/admin/accounts'); data = await r.json(); render(data); }
                    render(data);
                  </script>
                </body>
                </html>
                """;
    }

    private static void handleNotice(MiniHttpServer.Exchange ex) throws IOException {
        byte[] reqBody = readRequestBody(ex);
        String preview = new String(reqBody, 0, Math.min(reqBody.length, 200), StandardCharsets.UTF_8);
        System.out.printf("[HTTP-NOTICE] %s %s body=%s%n", ex.getRequestMethod(), ex.getRequestURI(), preview);
        byte[] payload = "{\"result\":0,\"content\":[]}".getBytes(StandardCharsets.UTF_8);
        send(ex, "application/json; charset=utf-8", payload);
    }

    private static void send(MiniHttpServer.Exchange ex, String contentType, byte[] payload) throws IOException {
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(200, payload.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(payload);
        }
    }
}
