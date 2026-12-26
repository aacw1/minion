package com.minion.core.mcp;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** MCP 管理器：状态机 + 惰性连接（首次 ensureConnectedAsync 才建连接）+ 全局工具表 + 路由（基于 aj-mcp-client 标准实现） */
public class McpManager {

    /** 重连（同步等待）上限：设置页「重连」与 call 路由的等待时间 */
    private static final long RECONNECT_TIMEOUT_MS = 10_000;

    public interface Listener {
        /** 状态或工具表变化（连接成功/失败/断开/工具更新） */
        void onStateChanged(McpServer server);
    }

    private final McpStore store;
    private final List<Listener> listeners = new ArrayList<Listener>();
    /** name → 已建立的客户端（连接成功后放入，disconnect/shutdown 移除） */
    private final Map<String, McpHandle> clients = new HashMap<String, McpHandle>();
    /** 每次连接/显式断开递增的 epoch；旧连接线程迟到完成时不得覆盖新状态。 */
    private final Map<String, Long> epochs = new HashMap<String, Long>();

    public McpManager(McpStore store) {
        this.store = store;
    }

    public List<McpServer> servers() { return store.list(); }

    /** 持久化服务器配置（设置页新建/编辑/删除后调用） */
    public void save() { store.save(); }

    public void addListener(Listener l) { if (l != null) listeners.add(l); }

    /** 注销监听（设置窗关闭时自注销，防反复开关累积面板引用） */
    public void removeListener(Listener l) { listeners.remove(l); }

    /** 惰性连接入口（幂等）：CONNECTING/CONNECTED 直接返回；否则后台线程连接 */
    public void ensureConnectedAsync(final String name) {
        final McpServer s = find(name);
        if (s == null || !s.enabled) return;
        final long epoch;
        synchronized (this) {
            if (s.state == McpServer.State.CONNECTING || s.state == McpServer.State.CONNECTED) return;
            epoch = nextEpoch(name);
            s.state = McpServer.State.CONNECTING;
            s.failReason = null;
            // 重连期间清空旧工具表：否则 UI/会话会显示「有 N 个工具」但实际连不上
            s.tools = new ArrayList<McpToolInfo>();
        }
        notifyListeners(s);
        Thread t = new Thread(new Runnable() {
            @Override public void run() { doConnect(s, epoch); }
        }, "mcp-connect-" + name);
        t.setDaemon(true);
        t.start();
    }

    /** 连接流程（连接线程内执行）：建客户端 → 握手 → 工具清单 → CONNECTED；异常 → FAILED + 原因 */
    private void doConnect(McpServer s, long epoch) {
        boolean publish = false;
        try {
            McpHandle client = new AjMcpClient(transportFactoryOf(s));
            try {
                client.connect();
                List<McpToolInfo> tools = client.listTools();
                synchronized (this) {
                    if (isEpoch(s.name, epoch) && s.state == McpServer.State.CONNECTING) {
                        clients.put(s.name, client);
                        s.tools = new ArrayList<McpToolInfo>(tools);
                        s.state = McpServer.State.CONNECTED;
                        publish = true;
                    }
                }
                if (!publish) client.close();
            } catch (Exception e) {
                client.close();
                throw e;
            }
        } catch (Exception e) {
            synchronized (this) {
                if (isEpoch(s.name, epoch) && s.state == McpServer.State.CONNECTING) {
                    s.state = McpServer.State.FAILED;
                    s.failReason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    // 失败不得保留上一次成功连接的工具表（否则「有工具却连不上」）
                    s.tools = new ArrayList<McpToolInfo>();
                    publish = true;
                }
            }
        }
        synchronized (this) { notifyAll(); }
        if (publish) notifyListeners(s);
    }

    private synchronized long nextEpoch(String name) {
        Long old = epochs.get(name);
        long next = (old == null ? 0L : old) + 1L;
        epochs.put(name, next);
        return next;
    }

    private synchronized boolean isEpoch(String name, long epoch) {
        Long cur = epochs.get(name);
        return cur != null && cur == epoch;
    }

    /**
     * 按传输类型构造传输工厂（每次连接尝试新建实例，配合 AjMcpClient 重试）：
     * stdio 用 minion 自实现（读循环容忍非协议行/UTF-8/三步握手脱离读线程）；streamable/sse 用库传输。
     */
    private static AjMcpClient.TransportFactory transportFactoryOf(final McpServer s) throws McpException {
        String t = McpServer.normalizedTransport(s.transport);
        if (McpServer.STREAMABLE.equals(t) || McpServer.SSE.equals(t)) {
            if (s.url == null || s.url.trim().isEmpty())
                throw new McpException("MCP 服务器缺少 URL 配置: " + s.name);
        }
        if (McpServer.STREAMABLE.equals(t)) {
            return new AjMcpClient.TransportFactory() {
                @Override public com.ajaxjs.mcp.client.transport.McpTransport create() {
                    return com.ajaxjs.mcp.client.transport.StreamableHttpTransport.builder()
                            .endpointUrl(s.url.trim())
                            .openEventStream(false)
                            .timeout(java.time.Duration.ofMillis(McpHandle.CALL_TIMEOUT_MS))
                            .requestHeaders(s.headers)
                            .build();
                }
            };
        }
        if (McpServer.SSE.equals(t)) {
            return new AjMcpClient.TransportFactory() {
                @Override public com.ajaxjs.mcp.client.transport.McpTransport create() {
                    return com.ajaxjs.mcp.client.transport.HttpMcpTransport.builder().sseUrl(s.url.trim()).build();
                }
            };
        }
        return new AjMcpClient.TransportFactory() {
            @Override public com.ajaxjs.mcp.client.transport.McpTransport create() {
                return MinionStdioTransport.builder()
                        .command(McpCommands.build(s.command, s.args))
                        .environment(s.env)
                        .logEvents(false)
                        .build();
            }
        };
    }

    /** 关闭连接：进程销毁 + 状态 DISCONNECTED + 清工具表 */
    public void disconnect(String name) {
        final McpServer s = find(name);
        if (s == null) return;
        McpHandle c;
        synchronized (this) {
            nextEpoch(name); // 正在握手的旧线程结果作废
            c = clients.remove(name);
            s.state = McpServer.State.DISCONNECTED;
            s.tools = new ArrayList<McpToolInfo>();
            s.failReason = null;
            notifyAll();
        }
        if (c != null) c.close();
        notifyListeners(s);
    }

    /** 重连（同步等待结果 ≤10s）：设置页「重连」按钮与 call 路由前调用 */
    public void reconnect(String name) {
        final McpServer s = find(name);
        if (s == null) return;
        ensureConnectedAsync(name);
        long deadline = System.currentTimeMillis() + RECONNECT_TIMEOUT_MS;
        synchronized (this) {
            while (s.state == McpServer.State.CONNECTING) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) return;
                try {
                    wait(remain);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    public List<McpToolInfo> toolsOf(String name) {
        McpServer s = find(name);
        return s == null ? new ArrayList<McpToolInfo>() : new ArrayList<McpToolInfo>(s.tools);
    }

    /** 路由工具调用：未连接先同步重连（≤10s）；失败抛 McpException（上层映射 ToolResult.error） */
    public String call(String serverName, String toolName, JsonObject args) throws Exception {
        McpServer s = find(serverName);
        if (s == null) throw new McpException("MCP 服务器不存在: " + serverName);
        McpHandle c;
        synchronized (this) {
            c = clients.get(serverName);
        }
        if (c == null) {
            reconnect(serverName);
            synchronized (this) {
                c = clients.get(serverName);
            }
        }
        if (c == null) {
            String reason = s.failReason == null ? "未连接" : s.failReason;
            throw new McpException("MCP 服务器不可用(" + serverName + "): " + reason);
        }
        try {
            return c.callTool(toolName, args);
        } catch (McpConnectionException e) {
            // 连接层失败（进程退出/流断开/空闲超时）：断开置 DISCONNECTED，下次调用走 reconnect 自动重建
            disconnect(serverName);
            throw e;
        }
    }

    /** 退出关停：全部断开 */
    public void shutdown() {
        for (McpServer s : new ArrayList<McpServer>(servers())) {
            disconnect(s.name);
        }
    }

    private McpServer find(String name) {
        for (McpServer s : servers()) {
            if (s.name != null && s.name.equals(name)) return s;
        }
        return null;
    }

    private void notifyListeners(McpServer s) {
        // 快照遍历：回调中可能 removeListener（GUI 自注销），直接遍历会 ConcurrentModificationException
        for (Listener l : new ArrayList<Listener>(listeners)) l.onStateChanged(s);
    }
}
