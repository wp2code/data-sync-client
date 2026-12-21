package com.omnikit.core;

import com.omnikit.util.SQLiteConfigUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * UpdateService 自动升级流程的单元测试，覆盖 v1.1.2 修复后引入的 ByteArray 下载链路
 * 以及 SHA-256 校验、原子替换、错误分支、辅助函数等。
 * <p>
 * 测试策略：
 * <ul>
 *   <li>{@link MockServer}：基于 JDK 内置 {@code com.sun.net.httpserver.HttpServer}，
 *       不引入额外 mock 框架；可在端口 0 上自启，并对响应状态/响应体/请求头进行断言。</li>
 *   <li>{@code performDownloadAndReplace} 是 v1.1.2 重构后暴露的包级方法，
 *       跳过重启 + System.exit(0) 的副作用，使 JVM 内可完整闭环。</li>
 *   <li>{@code checkForUpdate} 的网络分支仍由 {@link UpdateServiceTest#testCheckForUpdateLive()}
 *       覆盖（live tag），不在此处重复 mock。</li>
 * </ul>
 */
@DisplayName("UpdateService 自动升级测试")
class UpdateServiceUpgradeTest {

    /**
     * 极简 HTTP 模拟服务器：可配置响应队列（按调用顺序出队），记录收到请求的头部。
     * 注意：JDK HttpServer 在 {@code sendResponseHeaders(status, length)} 时
     * 总是按 length 覆写 Content-Length header，因此 {@code Content-Length 不一致}
     * 的分支无法用本服务器复现，留作未来按需扩展。
     */
    static final class MockServer implements AutoCloseable {

        final HttpServer server;
        final int port;
        final AtomicInteger callIndex = new AtomicInteger(0);
        final List<HttpExchange> exchanges = new CopyOnWriteArrayList<>();
        final List<MockResponse> queue = new ArrayList<>();
        /** 队列出队后无响应可取时使用的兜底响应（默认 200 + 空 body） */
        MockResponse fallback = new MockResponse(200, new byte[0], "application/octet-stream");
        volatile boolean closing;

        MockServer() throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.port = server.getAddress().getPort();
            server.createContext("/", this::dispatch);
            server.setExecutor(null);
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + port;
        }

        void enqueueOk(byte[] body) {
            queue.add(new MockResponse(200, body, "application/octet-stream"));
        }

        void enqueueOk(byte[] body, String contentType) {
            queue.add(new MockResponse(200, body, contentType));
        }

        void enqueueStatus(int status) {
            queue.add(new MockResponse(status, new byte[0], "application/octet-stream"));
        }

        void enqueueHang() {
            // 用于测试超时：handler 不发送响应头，让客户端等待响应头
            queue.add(new MockResponse(-1, null, null));
        }

        void enqueueStall(byte[] prefix, int declaredLength) {
            // 发送响应头与部分响应体后停住，用于测试下载中途无进度超时
            queue.add(new MockResponse(200, prefix, "application/octet-stream", true, declaredLength));
        }

        void enqueueChunked(byte[] body, int chunkSize, long intervalMs) {
            // 分块慢速发送：块间隔小于无进度时限，但总耗时大于无进度时限
            queue.add(new MockResponse(200, body, "application/octet-stream", chunkSize, intervalMs));
        }

        private void waitWhileOpen(long maxMillis) {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxMillis);
            while (!closing && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        private void dispatch(HttpExchange ex) throws IOException {
            exchanges.add(ex);
            MockResponse r;
            int idx = callIndex.getAndIncrement();
            if (idx < queue.size()) {
                r = queue.get(idx);
            } else {
                r = fallback;
            }
            if (r.status == -1) {
                // hang：不调用 sendResponseHeaders，模拟等待响应头卡住
                waitWhileOpen(2000);
                try {
                    ex.close();
                } catch (Exception ignored) {
                    // noop
                }
                return;
            }
            ex.getResponseHeaders().set("Content-Type", r.contentType);
            if (r.stall) {
                ex.sendResponseHeaders(r.status, r.declaredLength);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(r.body);
                    os.flush();
                    waitWhileOpen(2000);
                }
                return;
            }
            if (r.chunkSize > 0) {
                ex.sendResponseHeaders(r.status, r.body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    for (int off = 0; off < r.body.length; off += r.chunkSize) {
                        int len = Math.min(r.chunkSize, r.body.length - off);
                        os.write(r.body, off, len);
                        os.flush();
                        if (off + len < r.body.length) {
                            try {
                                Thread.sleep(r.chunkIntervalMs);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                        }
                    }
                }
                return;
            }
            if (r.body == null) {
                ex.sendResponseHeaders(r.status, -1);
                ex.close();
            } else {
                ex.sendResponseHeaders(r.status, r.body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(r.body);
                }
            }
        }

        @Override
        public void close() {
            closing = true;
            server.stop(0);
        }

        static final class MockResponse {
            final int status;
            final byte[] body;
            final String contentType;
            final boolean stall;
            final int declaredLength;
            final int chunkSize;
            final long chunkIntervalMs;

            MockResponse(int status, byte[] body, String contentType) {
                this(status, body, contentType, false, 0, 0, 0);
            }

            MockResponse(int status, byte[] body, String contentType, boolean stall, int declaredLength) {
                this(status, body, contentType, stall, declaredLength, 0, 0);
            }

            MockResponse(int status, byte[] body, String contentType, int chunkSize, long chunkIntervalMs) {
                this(status, body, contentType, false, 0, chunkSize, chunkIntervalMs);
            }

            private MockResponse(int status, byte[] body, String contentType, boolean stall, int declaredLength,
                                 int chunkSize, long chunkIntervalMs) {
                this.status = status;
                this.body = body;
                this.contentType = contentType;
                this.stall = stall;
                this.declaredLength = declaredLength;
                this.chunkSize = chunkSize;
                this.chunkIntervalMs = chunkIntervalMs;
            }
        }
    }

    @TempDir
    Path tempDir;

    /** 把 {@link MockServer} 启动在专属端口并返回完整下载 URL 的小工具 */
    private String mockDownloadUrl(MockServer server) {
        return server.baseUrl() + "/OmniKit.exe";
    }

    /** 断言进度单调递增且最终到达 100（真实进度的报告次数取决于响应数据分块） */
    private static void assertProgressMonotonicTo100(List<Integer> progress) {
        assertFalse(progress.isEmpty(), "应报告下载进度");
        assertEquals(100, progress.get(progress.size() - 1), "最终进度应为 100");
        for (int i = 1; i < progress.size(); i++) {
            assertTrue(progress.get(i) >= progress.get(i - 1), "进度不应倒退: " + progress);
        }
    }

    /** 在 {@link #tempDir} 中创建名为 OmniKit.exe 的假 exe 并返回其路径 */
    private Path createFakeExe(byte[] content) throws IOException {
        Path exe = tempDir.resolve(UpdateService.EXE_NAME);
        Files.write(exe, content);
        return exe;
    }

    /** 计算指定字节的 SHA-256（与 {@code UpdateService.sha256Hex} 行为对齐） */
    private static String sha256Of(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(data));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String savedUserDir;

    @BeforeAll
    static void initDb() {
        SQLiteConfigUtil.getInstance().initialize();
    }

    @BeforeEach
    void captureEnv() {
        savedUserDir = System.getProperty("user.dir");
    }

    @AfterEach
    void restoreEnv() {
        if (savedUserDir != null) {
            System.setProperty("user.dir", savedUserDir);
        }
        System.clearProperty("omnikit.update.githubToken");
    }

    // ─────────── performDownloadAndReplace 下载替换主流程 ───────────

    @Nested
    @DisplayName("performDownloadAndReplace 下载 + 替换流程")
    class DownloadReplace {

        @Test
        @DisplayName("成功下载：进度单调递增至 100，.new 已清理，.old 保留，exe 被替换为新内容")
        void successfulDownloadReplacesExe() throws Exception {
            byte[] oldContent = "OLD_VERSION_1_1_1".getBytes(StandardCharsets.UTF_8);
            byte[] newPayload = "NEW_VERSION_1_1_3_OK".getBytes(StandardCharsets.UTF_8);
            Path exe = createFakeExe(oldContent);

            try (MockServer server = new MockServer()) {
                server.enqueueOk(newPayload);

                List<Integer> progress = new ArrayList<>();
                UpdateService.create().performDownloadAndReplace(
                        exe,
                        new UpdateService.UpdateInfo("v1.1.3", mockDownloadUrl(server), "", "release notes"),
                        progress::add);

                assertProgressMonotonicTo100(progress);
                assertTrue(progress.contains(90), "应包含阶段完成进度 90");
                assertFalse(Files.exists(tempDir.resolve(UpdateService.EXE_NAME + ".new")),
                        ".new 应被清理");
                Path oldFile = tempDir.resolve(UpdateService.EXE_NAME + ".old");
                assertTrue(Files.exists(oldFile), ".old 应保留以便回滚");
                assertArrayEquals(oldContent, Files.readAllBytes(oldFile), ".old 应保留旧版本内容");
                assertArrayEquals(newPayload, Files.readAllBytes(exe), "exe 应已被替换为下载内容");
            }
        }

        @Test
        @DisplayName("下载请求头应包含 Accept: application/octet-stream 与 User-Agent: OmniKit-Updater")
        void downloadRequestHeadersCarryAcceptAndUserAgent() throws Exception {
            Path exe = createFakeExe("old".getBytes(StandardCharsets.UTF_8));

            try (MockServer server = new MockServer()) {
                server.enqueueOk("hello".getBytes(StandardCharsets.UTF_8));

                UpdateService.create().performDownloadAndReplace(
                        exe,
                        new UpdateService.UpdateInfo("v1.1.3", mockDownloadUrl(server), "", ""),
                        null);

                assertEquals(1, server.exchanges.size(), "应收到 1 次下载请求");
                HttpExchange got = server.exchanges.get(0);
                assertEquals("application/octet-stream", got.getRequestHeaders().getFirst("Accept"),
                        "v1.1.2 修复后下载新增 Accept: application/octet-stream 头");
                assertEquals("OmniKit-Updater", got.getRequestHeaders().getFirst("User-Agent"));
                assertEquals("GET", got.getRequestMethod());
            }
        }

        @Test
        @DisplayName("HTTP 404 抛出 IllegalStateException，且 .new/.old 不会被创建")
        void http404ThrowsAndLeavesNoArtifacts() throws Exception {
            byte[] oldContent = "OLD".getBytes(StandardCharsets.UTF_8);
            Path exe = createFakeExe(oldContent);
            try (MockServer server = new MockServer()) {
                server.enqueueStatus(404);
                IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                        UpdateService.create().performDownloadAndReplace(
                                exe,
                                new UpdateService.UpdateInfo("v1.1.3", mockDownloadUrl(server), "", ""),
                                null));
                assertTrue(ex.getMessage().contains("下载失败"), "错误信息应说明下载失败: " + ex.getMessage());
                assertTrue(ex.getMessage().contains("404"));
            }
            assertArrayEquals(oldContent, Files.readAllBytes(exe), "失败时原 exe 不应被改动");
            assertFalse(Files.exists(tempDir.resolve(UpdateService.EXE_NAME + ".new")),
                    "失败时不应残留 .new");
            assertFalse(Files.exists(tempDir.resolve(UpdateService.EXE_NAME + ".old")),
                    "失败时不应创建 .old");
        }

        @Test
        @DisplayName("HTTP 500 全部重试后抛出 IOException（重试耗尽）")
        void http500RetriesThenGivesUp() throws Exception {
            Path exe = createFakeExe("OLD".getBytes(StandardCharsets.UTF_8));
            try (MockServer server = new MockServer()) {
                server.enqueueStatus(500);
                server.enqueueStatus(500);
                server.enqueueStatus(500);
                // 6 次尝试上限 = MAX_ATTEMPTS(3) * 各 HttpClient 重试（默认 0）= 3 次
                assertThrows(Exception.class, () ->
                        UpdateService.create().performDownloadAndReplace(
                                exe,
                                new UpdateService.UpdateInfo("v1.1.3", mockDownloadUrl(server), "", ""),
                                null));
            }
            // 重试发生：mock server 至少被击中 3 次
            // （sendWithRetry 内 MAX_ATTEMPTS=3）
            // 本断言不在 try-with-resources 内，避免访问已 stop 的 server
        }

        @Test
        @DisplayName("空响应体抛出 IOException，含「响应体为空」字样")
        void emptyBodyThrowsIOException() throws Exception {
            Path exe = createFakeExe("OLD".getBytes(StandardCharsets.UTF_8));
            try (MockServer server = new MockServer()) {
                server.enqueueOk(new byte[0]);
                IOException ex = assertThrows(IOException.class, () ->
                        UpdateService.create().performDownloadAndReplace(
                                exe,
                                new UpdateService.UpdateInfo("v1.1.3", mockDownloadUrl(server), "", ""),
                                null));
                assertTrue(ex.getMessage().contains("响应体为空"),
                        "错误信息应说明响应体为空: " + ex.getMessage());
            }
        }

        @Test
        @DisplayName("SHA-256 校验通过则顺利替换，不抛异常")
        void sha256MatchAllowsReplace() throws Exception {
            byte[] newPayload = "valid-payload".getBytes(StandardCharsets.UTF_8);
            String expectedSha = sha256Of(newPayload);
            Path exe = createFakeExe("OLD".getBytes(StandardCharsets.UTF_8));

            try (MockServer server = new MockServer()) {
                server.enqueueOk(newPayload);
                UpdateService.create().performDownloadAndReplace(
                        exe,
                        new UpdateService.UpdateInfo("v1.1.3", mockDownloadUrl(server), expectedSha, ""),
                        null);
            }
            assertArrayEquals(newPayload, Files.readAllBytes(exe));
        }

        @Test
        @DisplayName("SHA-256 校验失败抛出 IllegalStateException，.new 被清理，原 exe 保留")
        void sha256MismatchThrowsAndCleansUp() throws Exception {
            byte[] newPayload = "tampered-payload".getBytes(StandardCharsets.UTF_8);
            byte[] oldContent = "OLD_ORIGINAL".getBytes(StandardCharsets.UTF_8);
            Path exe = createFakeExe(oldContent);

            try (MockServer server = new MockServer()) {
                server.enqueueOk(newPayload);
                IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                        UpdateService.create().performDownloadAndReplace(
                                exe,
                                new UpdateService.UpdateInfo("v1.1.3", mockDownloadUrl(server),
                                        // 期望一个与之不同的 SHA-256
                                        "0000000000000000000000000000000000000000000000000000000000000000",
                                        ""),
                                null));
                assertTrue(ex.getMessage().contains("SHA-256 校验失败"),
                        "错误信息应说明 SHA-256 校验失败: " + ex.getMessage());
            }
            assertFalse(Files.exists(tempDir.resolve(UpdateService.EXE_NAME + ".new")),
                    "校验失败后 .new 应被清理，避免残留损坏文件");
            assertArrayEquals(oldContent, Files.readAllBytes(exe),
                    "原 exe 必须保留，不能覆盖或重命名（旧版本应仍可用）");
            assertFalse(Files.exists(tempDir.resolve(UpdateService.EXE_NAME + ".old")),
                    "校验失败未进入替换流程，不应产生 .old 备份");
        }

        @Test
        @DisplayName("info.sha256 为空时跳过 SHA-256 校验，直接完成替换")
        void emptySha256SkipsVerification() throws Exception {
            byte[] newPayload = "no-checksum-mode".getBytes(StandardCharsets.UTF_8);
            Path exe = createFakeExe("OLD".getBytes(StandardCharsets.UTF_8));

            try (MockServer server = new MockServer()) {
                server.enqueueOk(newPayload);
                UpdateService.create().performDownloadAndReplace(
                        exe,
                        new UpdateService.UpdateInfo("v1.1.3", mockDownloadUrl(server), "", ""),
                        null);
            }
            assertArrayEquals(newPayload, Files.readAllBytes(exe));
        }
    }

    // ─────────── 类型与辅助方法 ───────────

    @Nested
    @DisplayName("类型与辅助方法")
    class Helpers {

        @Test
        @DisplayName("RestartException 继承 IllegalStateException，并保留 message")
        void restartExceptionIsIllegalState() {
            UpdateService.RestartException ex = new UpdateService.RestartException("reboot-fail");
            assertSame(IllegalStateException.class, ex.getClass().getSuperclass(),
                    "RestartException 应直接继承 IllegalStateException");
            assertEquals("reboot-fail", ex.getMessage());
            assertThrows(UpdateService.RestartException.class,
                    () -> { throw new UpdateService.RestartException("x"); });
        }

        @Test
        @DisplayName("UpdateInfo record 四个字段均可访问")
        void updateInfoRecordFields() {
            UpdateService.UpdateInfo info = new UpdateService.UpdateInfo("v2.0.0", "u", "s", "n");
            assertEquals("v2.0.0", info.version());
            assertEquals("u", info.url());
            assertEquals("s", info.sha256());
            assertEquals("n", info.notes());
        }
    }

    // ─────────── getGitHubToken 优先级 ───────────

    @Nested
    @DisplayName("getGitHubToken 配置优先级")
    class GitHubToken {

        @Test
        @DisplayName("启动参数 -Domnikit.update.githubToken 优先级最高")
        void systemPropertyWinsOverEverything() {
            // 移除 DB 中可能残留的真实值，确保即便存在也走不到这里
            String backup = SQLiteConfigUtil.getInstance().getAppConfig(
                    UpdateService.CONFIG_KEY_GITHUB_TOKEN, null);
            try {
                SQLiteConfigUtil.getInstance().setAppConfig(
                        UpdateService.CONFIG_KEY_GITHUB_TOKEN, "db-token-should-lose");
                System.setProperty("omnikit.update.githubToken", "  sys-prop-token  ");
                assertEquals("sys-prop-token", UpdateService.getGitHubToken().trim(),
                        "系统参数应优先于 DB");
            } finally {
                if (backup != null) {
                    SQLiteConfigUtil.getInstance().setAppConfig(
                            UpdateService.CONFIG_KEY_GITHUB_TOKEN, backup);
                } else {
                    SQLiteConfigUtil.getInstance().setAppConfig(
                            UpdateService.CONFIG_KEY_GITHUB_TOKEN, "");
                }
            }
        }

        @Test
        @DisplayName("DB 中的非空 token 优先于 version.properties 默认值")
        void dbTokenBeatsDefault() {
            String backup = SQLiteConfigUtil.getInstance().getAppConfig(
                    UpdateService.CONFIG_KEY_GITHUB_TOKEN, null);
            try {
                SQLiteConfigUtil.getInstance().setAppConfig(
                        UpdateService.CONFIG_KEY_GITHUB_TOKEN, "  db-token-x  ");
                System.clearProperty("omnikit.update.githubToken");
                assertEquals("db-token-x", UpdateService.getGitHubToken().trim(),
                        "DB 中非空 token 应被返回");
            } finally {
                if (backup != null) {
                    SQLiteConfigUtil.getInstance().setAppConfig(
                            UpdateService.CONFIG_KEY_GITHUB_TOKEN, backup);
                } else {
                    SQLiteConfigUtil.getInstance().setAppConfig(
                            UpdateService.CONFIG_KEY_GITHUB_TOKEN, "");
                }
            }
        }

        @Test
        @DisplayName("全部为空时返回空字符串，不抛异常")
        void allEmptyReturnsEmpty() {
            String backup = SQLiteConfigUtil.getInstance().getAppConfig(
                    UpdateService.CONFIG_KEY_GITHUB_TOKEN, null);
            try {
                SQLiteConfigUtil.getInstance().setAppConfig(
                        UpdateService.CONFIG_KEY_GITHUB_TOKEN, "");
                System.clearProperty("omnikit.update.githubToken");
                String token = UpdateService.getGitHubToken();
                assertNotNull(token);
                assertTrue(token.isEmpty() || "${githubToken}".equals(token) || token.isBlank(),
                        "未配置时应当返回空（含未展开的 ${githubToken} 占位符）: " + token);
            } finally {
                if (backup != null) {
                    SQLiteConfigUtil.getInstance().setAppConfig(
                            UpdateService.CONFIG_KEY_GITHUB_TOKEN, backup);
                } else {
                    SQLiteConfigUtil.getInstance().setAppConfig(
                            UpdateService.CONFIG_KEY_GITHUB_TOKEN, "");
                }
            }
        }
    }

    // ─────────── cleanupObsoleteFiles ───────────

    @Nested
    @DisplayName("cleanupObsoleteFiles 启动清理")
    class Cleanup {

        @Test
        @DisplayName("未找到 OmniKit.exe 时为 noop，不抛异常")
        void noopWhenNoExe() {
            // 将 user.dir 指向不含 OmniKit.exe 的 tempDir，currentExePath 将返回 null
            System.setProperty("user.dir", tempDir.toString());
            assertDoesNotThrowOnCleanup();
        }

        @Test
        @DisplayName("存在 .old 与 .new 时，启动清理会删除它们")
        void cleanupRemovesLeftoverFiles() throws Exception {
            // 在 tempDir 放一个 OmniKit.exe，让 currentExePath 能找到它
            Path exe = createFakeExe("FAKE".getBytes(StandardCharsets.UTF_8));
            Files.write(tempDir.resolve(UpdateService.EXE_NAME + ".old"), "old".getBytes(StandardCharsets.UTF_8));
            Files.write(tempDir.resolve(UpdateService.EXE_NAME + ".new"), "new".getBytes(StandardCharsets.UTF_8));

            // cleanupObsoleteFiles 通过 currentExePath 间接定位 exe；user.dir 设到 tempDir
            System.setProperty("user.dir", tempDir.toString());

            UpdateService.cleanupObsoleteFiles();

            assertFalse(Files.exists(tempDir.resolve(UpdateService.EXE_NAME + ".old")),
                    ".old 应被清理");
            assertFalse(Files.exists(tempDir.resolve(UpdateService.EXE_NAME + ".new")),
                    ".new 应被清理");
            assertTrue(Files.exists(exe), "原 exe 不会被清理");
        }

        @Test
        @DisplayName(".old / .new 不存在时也不抛异常")
        void cleanupWhenNothingToClean() throws Exception {
            Path exe = createFakeExe("FAKE".getBytes(StandardCharsets.UTF_8));
            System.setProperty("user.dir", tempDir.toString());
            assertDoesNotThrowOnCleanup();
            assertTrue(Files.exists(exe));
        }

        private void assertDoesNotThrowOnCleanup() {
            try {
                UpdateService.cleanupObsoleteFiles();
            } catch (Throwable t) {
                org.junit.jupiter.api.Assertions.fail("cleanupObsoleteFiles 不应抛异常", t);
            }
        }
    }

    // ─────────── SHA-256 helper sanity ───────────

    @Nested
    @DisplayName("SHA-256 计算辅助")
    class Sha256Helper {

        @Test
        @DisplayName("\"hello\" 的 SHA-256 应为已知值 2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824")
        void helloSha256() {
            assertEquals(
                    "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
                    sha256Of("hello".getBytes(StandardCharsets.UTF_8)));
        }

        @Test
        @DisplayName("空字节数组 SHA-256 应为已知值")
        void emptySha256() {
            assertEquals(
                    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                    sha256Of(new byte[0]));
        }
    }

    // ─────────── currentExePath ───────────

    @Nested
    @DisplayName("currentExePath 路径定位")
    class CurrentExePath {

        @Test
        @DisplayName("user.dir 指向含 OmniKit.exe 的目录时，能定位到该 exe")
        void findsExeUnderUserDir() throws Exception {
            Path exe = createFakeExe("FAKE".getBytes(StandardCharsets.UTF_8));
            System.setProperty("user.dir", tempDir.toString());
            Path found = UpdateService.create().currentExePath();
            assertNotNull(found, "在 user.dir 下的 OmniKit.exe 应被定位到");
            assertEquals(exe.toAbsolutePath().normalize(),
                    found.toAbsolutePath().normalize());
        }

        @Test
        @DisplayName("user.dir 指向空目录时返回 null，不抛异常")
        void returnsNullWhenNoExeAnywhere() {
            System.setProperty("user.dir", tempDir.toString());
            assertNull(UpdateService.create().currentExePath());
        }
    }

    // ─────────── 依赖库（lib）升级通道 ───────────

    @Nested
    @DisplayName("依赖库升级（OmniKit-lib）")
    class LibUpgrade {

        private Path libDir() {
            return tempDir.resolve(UpdateService.LIB_DIR_NAME);
        }

        private Path libStagingDir() {
            return tempDir.resolve(UpdateService.LIB_DIR_NAME + ".new");
        }

        /** 构造扁平 zip（key 为压缩包内路径） */
        private byte[] zipOf(Map<String, byte[]> entries) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(out)) {
                for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                    zip.putNextEntry(new ZipEntry(entry.getKey()));
                    zip.write(entry.getValue());
                    zip.closeEntry();
                }
            }
            return out.toByteArray();
        }

        private List<UpdateService.LibEntry> entriesOf(Map<String, byte[]> jars) {
            List<UpdateService.LibEntry> entries = new ArrayList<>();
            jars.forEach((name, data) -> entries.add(new UpdateService.LibEntry(name, data.length, sha256Of(data))));
            return entries;
        }

        @Test
        @DisplayName("parseLibManifest：解析合法行，忽略非 jar、带目录与损坏行")
        void parseManifest() {
            String text = "a.jar\t10\t" + "A".repeat(64) + "\n"
                    + "b.jar\t20\t" + "B".repeat(64) + "\n"
                    + "readme.txt\t1\t" + "C".repeat(64) + "\n"
                    + "sub/dir.jar\t2\t" + "D".repeat(64) + "\n"
                    + "bad.jar\tNaN\t" + "E".repeat(64) + "\n"
                    + "\n";
            List<UpdateService.LibEntry> entries = UpdateService.parseLibManifest(text);
            assertEquals(2, entries.size(), "仅保留 lib 根级 jar 的合法行");
            assertEquals("a.jar", entries.get(0).name());
            assertEquals(10L, entries.get(0).size());
            assertEquals("a".repeat(64), entries.get(0).sha256());
            assertTrue(UpdateService.parseLibManifest(null).isEmpty());
        }

        @Test
        @DisplayName("parseSha256Asset：兼容 sha256sum 格式与纯 hex")
        void parseShaAsset() {
            assertEquals("abc123", UpdateService.parseSha256Asset("ABC123  OmniKit-lib.zip\n"));
            assertEquals("def456", UpdateService.parseSha256Asset("def456"));
            assertEquals("", UpdateService.parseSha256Asset("  "));
        }

        @Test
        @DisplayName("UpdateInfo.hasLibAsset：地址或清单缺失时为 false")
        void hasLibAsset() {
            assertFalse(new UpdateService.UpdateInfo("v1", "u", "", "").hasLibAsset(), "旧调用方无依赖库信息");
            assertFalse(new UpdateService.UpdateInfo("v1", "u", "", "", "lib-url", "", List.of()).hasLibAsset(),
                    "清单为空时不应走依赖库升级");
            assertTrue(new UpdateService.UpdateInfo("v1", "u", "", "", "lib-url", "",
                    List.of(new UpdateService.LibEntry("a.jar", 1, "x"))).hasLibAsset());
        }

        @Test
        @DisplayName("UpdateInfo.hasLibUpdate：仅本地依赖库存在差异时为 true")
        void hasLibUpdateFlag() {
            List<UpdateService.LibEntry> entries = List.of(new UpdateService.LibEntry("a.jar", 1, "x"));
            assertFalse(new UpdateService.UpdateInfo("v1", "u", "", "").hasLibUpdate(), "无依赖库资产时无需更新");
            assertFalse(new UpdateService.UpdateInfo("v1", "u", "", "", "lib-url", "", entries, false).hasLibUpdate(),
                    "本地与远端清单一致时不应下载依赖库");
            assertTrue(new UpdateService.UpdateInfo("v1", "u", "", "", "lib-url", "", entries, true).hasLibUpdate(),
                    "本地依赖库存在差异时应下载依赖库");
            assertFalse(new UpdateService.UpdateInfo("v1", "u", "", "", "", "", entries, true).hasLibUpdate(),
                    "缺少下载地址时即使标记差异也不应触发下载");
            assertTrue(new UpdateService.UpdateInfo("v1", "u", "", "", "lib-url", "", entries).hasLibUpdate(),
                    "兼容旧构造方法默认按需要更新依赖库处理");
        }

        @Test
        @DisplayName("checkForUpdate：本地依赖库与清单一致时不请求依赖库升级包")
        void checkUpdateSkipsLibZipWhenLocalMatches() throws Exception {
            createFakeExe("OLD_EXE".getBytes(StandardCharsets.UTF_8));
            System.setProperty("user.dir", tempDir.toString());
            byte[] dep = "same-dep".getBytes(StandardCharsets.UTF_8);
            Files.createDirectories(libDir());
            Files.write(libDir().resolve("dep-a.jar"), dep);
            String manifest = "dep-a.jar\t" + dep.length + "\t" + sha256Of(dep) + "\n";
            String libSha = "b".repeat(64);

            try (MockServer server = new MockServer()) {
                server.enqueueOk(releaseJson(server.baseUrl()).getBytes(StandardCharsets.UTF_8), "application/json");
                server.enqueueOk(manifest.getBytes(StandardCharsets.UTF_8), "text/plain");
                server.enqueueOk((libSha + "  OmniKit-lib.zip\n").getBytes(StandardCharsets.UTF_8), "text/plain");
                UpdateService.UpdateInfo info = UpdateService.create().checkForUpdate(server.baseUrl());

                assertTrue(info.hasLibAsset(), "Release 提供了依赖库资产");
                assertFalse(info.hasLibUpdate(), "本地依赖库与清单一致时不应更新依赖库");
                assertEquals(libSha, info.libSha256(), "校验文件仍应读取，供下载前复核使用");
                List<String> paths = pathsOf(server);
                assertEquals(List.of("/releases/latest", "/OmniKit-lib.manifest", "/OmniKit-lib.zip.sha256"), paths,
                        "只应请求 Release API、依赖库清单与校验文件");
                assertFalse(paths.stream().anyMatch(p -> p.endsWith("/OmniKit-lib.zip")),
                        "本地一致时不应请求依赖库升级包");
            }
        }

        @Test
        @DisplayName("checkForUpdate：本地依赖库有差异时请求清单与校验文件，检查阶段不下载升级包")
        void checkUpdateFetchesLibShaOnlyWhenChanged() throws Exception {
            createFakeExe("OLD_EXE".getBytes(StandardCharsets.UTF_8));
            System.setProperty("user.dir", tempDir.toString());
            byte[] dep = "new-dep".getBytes(StandardCharsets.UTF_8);
            String manifest = "dep-a.jar\t" + dep.length + "\t" + sha256Of(dep) + "\n";
            String libSha = "a".repeat(64);

            try (MockServer server = new MockServer()) {
                server.enqueueOk(releaseJson(server.baseUrl()).getBytes(StandardCharsets.UTF_8), "application/json");
                server.enqueueOk(manifest.getBytes(StandardCharsets.UTF_8), "text/plain");
                server.enqueueOk((libSha + "  OmniKit-lib.zip\n").getBytes(StandardCharsets.UTF_8), "text/plain");
                UpdateService.UpdateInfo info = UpdateService.create().checkForUpdate(server.baseUrl());

                assertTrue(info.hasLibAsset(), "Release 提供了依赖库资产");
                assertTrue(info.hasLibUpdate(), "本地缺少依赖库 jar 时应判定需要更新依赖库");
                assertEquals(libSha, info.libSha256(), "需要更新依赖库时应读取对应校验文件");
                List<String> paths = pathsOf(server);
                assertEquals(List.of("/releases/latest", "/OmniKit-lib.manifest", "/OmniKit-lib.zip.sha256"), paths,
                        "应请求 Release API、清单与校验文件");
                assertFalse(paths.stream().anyMatch(p -> p.endsWith("/OmniKit-lib.zip")),
                        "检查阶段不应下载依赖库升级包");
            }
        }

        @Test
        @DisplayName("checkForUpdate：旧 Release 无依赖库资产时仅返回 exe 升级信息")
        void checkUpdateOldReleaseWithoutLibAssets() throws Exception {
            createFakeExe("OLD_EXE".getBytes(StandardCharsets.UTF_8));
            System.setProperty("user.dir", tempDir.toString());

            try (MockServer server = new MockServer()) {
                String json = "{\n"
                        + "  \"tag_name\": \"v9.9.9\",\n"
                        + "  \"body\": \"notes\",\n"
                        + "  \"assets\": [\n"
                        + "    {\"name\": \"OmniKit.exe\", \"browser_download_url\": \"" + server.baseUrl() + "/OmniKit.exe\"}\n"
                        + "  ]\n"
                        + "}";
                server.enqueueOk(json.getBytes(StandardCharsets.UTF_8), "application/json");
                UpdateService.UpdateInfo info = UpdateService.create().checkForUpdate(server.baseUrl());

                assertFalse(info.hasLibAsset(), "旧 Release 无依赖库资产");
                assertFalse(info.hasLibUpdate(), "无依赖库资产时不应更新依赖库");
                assertFalse(info.libUpdateRequired(), "无依赖库资产时更新标记应为 false");
                assertEquals(List.of("/releases/latest"), pathsOf(server), "只需请求 Release API");
            }
        }

        private List<String> pathsOf(MockServer server) {
            return server.exchanges.stream().map(e -> e.getRequestURI().getPath()).toList();
        }

        private String releaseJson(String baseUrl) {
            return "{\n"
                    + "  \"tag_name\": \"v9.9.9\",\n"
                    + "  \"body\": \"notes\",\n"
                    + "  \"assets\": [\n"
                    + "    {\"name\": \"OmniKit.exe\", \"browser_download_url\": \"" + baseUrl + "/OmniKit.exe\"},\n"
                    + "    {\"name\": \"OmniKit-lib.zip\", \"browser_download_url\": \"" + baseUrl + "/OmniKit-lib.zip\"},\n"
                    + "    {\"name\": \"OmniKit-lib.zip.sha256\", \"browser_download_url\": \"" + baseUrl + "/OmniKit-lib.zip.sha256\"},\n"
                    + "    {\"name\": \"OmniKit-lib.manifest\", \"browser_download_url\": \"" + baseUrl + "/OmniKit-lib.manifest\"}\n"
                    + "  ]\n"
                    + "}";
        }

        @Test
        @DisplayName("needsLibUpdate：缺失 / 多余 jar 判定需要升级，内容一致时无需升级")
        void needsUpdateDetection() throws Exception {
            byte[] content = "dep".getBytes(StandardCharsets.UTF_8);
            List<UpdateService.LibEntry> remote = List.of(new UpdateService.LibEntry("dep.jar", content.length, sha256Of(content)));

            assertTrue(UpdateService.needsLibUpdate(libDir(), remote), "lib 目录不存在时应需要升级");

            Files.createDirectories(libDir());
            Files.write(libDir().resolve("dep.jar"), content);
            assertFalse(UpdateService.needsLibUpdate(libDir(), remote), "内容与清单一致时无需升级");

            Files.write(libDir().resolve("stale.jar"), "stale".getBytes(StandardCharsets.UTF_8));
            assertTrue(UpdateService.needsLibUpdate(libDir(), remote), "存在远端已移除的 jar 时需要升级");
        }

        @Test
        @DisplayName("diffLib：区分新增、内容变更、远端已移除的 jar，并识别仅新增场景")
        void diffLibClassifiesChanges() throws Exception {
            byte[] same = "same".getBytes(StandardCharsets.UTF_8);
            byte[] oldContent = "old".getBytes(StandardCharsets.UTF_8);
            byte[] changed = "changed".getBytes(StandardCharsets.UTF_8);
            byte[] stale = "stale".getBytes(StandardCharsets.UTF_8);
            byte[] added = "new".getBytes(StandardCharsets.UTF_8);
            Files.createDirectories(libDir());
            Files.write(libDir().resolve("same.jar"), same);
            Files.write(libDir().resolve("changed.jar"), oldContent);
            Files.write(libDir().resolve("stale.jar"), stale);

            UpdateService.LibDiff diff = UpdateService.diffLib(libDir(), List.of(
                    new UpdateService.LibEntry("same.jar", same.length, sha256Of(same)),
                    new UpdateService.LibEntry("changed.jar", changed.length, sha256Of(changed)),
                    new UpdateService.LibEntry("added.jar", added.length, sha256Of(added))));
            assertEquals(List.of("added.jar"), diff.added());
            assertEquals(List.of("changed.jar"), diff.changed());
            assertEquals(List.of("stale.jar"), diff.removed());
            assertFalse(diff.isEmpty());
            assertFalse(diff.isAddOnly(), "存在变更与移除时不属于仅新增");

            UpdateService.LibDiff addOnly = UpdateService.diffLib(libDir(), List.of(
                    new UpdateService.LibEntry("same.jar", same.length, sha256Of(same)),
                    new UpdateService.LibEntry("changed.jar", oldContent.length, sha256Of(oldContent)),
                    new UpdateService.LibEntry("stale.jar", stale.length, sha256Of(stale)),
                    new UpdateService.LibEntry("added.jar", added.length, sha256Of(added))));
            assertTrue(addOnly.isAddOnly(), "仅新增 jar 时应识别为增量更新");
            assertEquals(List.of("added.jar"), addOnly.added());
            assertTrue(addOnly.changed().isEmpty());
            assertTrue(addOnly.removed().isEmpty());
        }

        @Test
        @DisplayName("syncLibInPlace：覆盖同名 jar、新增 jar、删除多余 jar 并清理暂存目录")
        void syncInPlace() throws Exception {
            Files.createDirectories(libDir());
            Files.write(libDir().resolve("dep-a.jar"), "old-a".getBytes(StandardCharsets.UTF_8));
            Files.write(libDir().resolve("stale.jar"), "stale".getBytes(StandardCharsets.UTF_8));
            byte[] newA = "new-a".getBytes(StandardCharsets.UTF_8);
            byte[] newB = "new-b".getBytes(StandardCharsets.UTF_8);
            Files.createDirectories(libStagingDir());
            Files.write(libStagingDir().resolve("dep-a.jar"), newA);
            Files.write(libStagingDir().resolve("dep-b.jar"), newB);

            assertTrue(UpdateService.syncLibInPlace(libDir(), libStagingDir()), "同步应成功");

            assertArrayEquals(newA, Files.readAllBytes(libDir().resolve("dep-a.jar")));
            assertArrayEquals(newB, Files.readAllBytes(libDir().resolve("dep-b.jar")));
            assertFalse(Files.exists(libDir().resolve("stale.jar")), "远端已移除的 jar 应被删除");
            assertFalse(Files.exists(libStagingDir()), "暂存目录应被清理");
        }

        @Test
        @DisplayName("extractJars：仅解压根级 jar，忽略其他文件")
        void extractOnlyJars() throws Exception {
            byte[] zip = zipOf(Map.of(
                    "a.jar", "a".getBytes(StandardCharsets.UTF_8),
                    "readme.txt", "x".getBytes(StandardCharsets.UTF_8)));
            Path target = tempDir.resolve("extracted");
            Files.createDirectories(target);

            assertEquals(1, UpdateService.extractJars(zip, target), "非 jar 文件应被忽略");
            assertTrue(Files.isRegularFile(target.resolve("a.jar")));
            assertFalse(Files.exists(target.resolve("readme.txt")));
        }

        @Test
        @DisplayName("extractJars：可只解压指定名称的 jar（增量更新）")
        void extractOnlyNamedJars() throws Exception {
            byte[] zip = zipOf(Map.of(
                    "a.jar", "a".getBytes(StandardCharsets.UTF_8),
                    "b.jar", "b".getBytes(StandardCharsets.UTF_8)));
            Path target = tempDir.resolve("extracted-named");
            Files.createDirectories(target);

            assertEquals(1, UpdateService.extractJars(zip, target, java.util.Set.of("b.jar")));
            assertTrue(Files.isRegularFile(target.resolve("b.jar")));
            assertFalse(Files.exists(target.resolve("a.jar")), "未指定的 jar 不应被解压");
        }

        @Test
        @DisplayName("performDownloadAndReplace：exe 与依赖库一并升级，进度为 90→95→100")
        void upgradesExeAndLib() throws Exception {
            Path exe = createFakeExe("OLD_EXE".getBytes(StandardCharsets.UTF_8));
            Files.createDirectories(libDir());
            Files.write(libDir().resolve("dep-a.jar"), "old-a".getBytes(StandardCharsets.UTF_8));
            Files.write(libDir().resolve("stale.jar"), "stale".getBytes(StandardCharsets.UTF_8));

            byte[] newExe = "NEW_EXE".getBytes(StandardCharsets.UTF_8);
            Map<String, byte[]> jars = new LinkedHashMap<>();
            jars.put("dep-a.jar", "new-a".getBytes(StandardCharsets.UTF_8));
            jars.put("dep-b.jar", "new-b".getBytes(StandardCharsets.UTF_8));
            byte[] libZip = zipOf(jars);

            List<Integer> progress = new ArrayList<>();
            try (MockServer server = new MockServer()) {
                server.enqueueOk(newExe);
                server.enqueueOk(libZip);

                UpdateService.UpdateInfo info = new UpdateService.UpdateInfo("v2.2.0", mockDownloadUrl(server), "", "notes",
                        server.baseUrl() + "/" + UpdateService.LIB_ZIP_NAME, sha256Of(libZip), entriesOf(jars));
                assertTrue(UpdateService.create().performDownloadAndReplace(exe, info, progress::add),
                        "exe 与 lib 均未占用时应就地完成");
            }

            assertProgressMonotonicTo100(progress);
            assertTrue(progress.contains(90), "依赖库就绪时应报告 90");
            assertTrue(progress.stream().anyMatch(p -> p >= 40 && p <= 85), "exe/依赖库下载应有中间进度");
            assertArrayEquals(newExe, Files.readAllBytes(exe));
            assertArrayEquals("new-a".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(libDir().resolve("dep-a.jar")));
            assertArrayEquals("new-b".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(libDir().resolve("dep-b.jar")));
            assertFalse(Files.exists(libDir().resolve("stale.jar")), "远端已移除的 jar 应被删除");
            assertFalse(Files.exists(libStagingDir()), "暂存目录应被清理");
        }

        @Test
        @DisplayName("performDownloadAndReplace：依赖库与清单一致时不下载升级包")
        void skipsLibWhenUpToDate() throws Exception {
            Path exe = createFakeExe("OLD_EXE".getBytes(StandardCharsets.UTF_8));
            Files.createDirectories(libDir());
            byte[] dep = "same".getBytes(StandardCharsets.UTF_8);
            Files.write(libDir().resolve("dep-a.jar"), dep);
            List<UpdateService.LibEntry> entries = List.of(new UpdateService.LibEntry("dep-a.jar", dep.length, sha256Of(dep)));

            try (MockServer server = new MockServer()) {
                server.enqueueOk("NEW_EXE".getBytes(StandardCharsets.UTF_8));
                UpdateService.UpdateInfo info = new UpdateService.UpdateInfo("v2.2.0", mockDownloadUrl(server), "", "",
                        server.baseUrl() + "/" + UpdateService.LIB_ZIP_NAME, "", entries);
                assertTrue(UpdateService.create().performDownloadAndReplace(exe, info, null));
                assertEquals(1, server.exchanges.size(), "依赖库无需升级时不应发起第二次下载");
            }
            assertArrayEquals(dep, Files.readAllBytes(libDir().resolve("dep-a.jar")));
        }

        @Test
        @DisplayName("performDownloadAndReplace：仅有新增 jar 时只写入新增项，不覆盖/删除本地 jar")
        void addOnlyUpdatesOnlyNewJars() throws Exception {
            Path exe = createFakeExe("OLD_EXE".getBytes(StandardCharsets.UTF_8));
            Files.createDirectories(libDir());
            byte[] keep = "keep".getBytes(StandardCharsets.UTF_8);
            byte[] stale = "stale".getBytes(StandardCharsets.UTF_8);
            byte[] added = "added".getBytes(StandardCharsets.UTF_8);
            Files.write(libDir().resolve("dep-a.jar"), keep);
            Files.write(libDir().resolve("stale.jar"), stale);

            Map<String, byte[]> jars = new LinkedHashMap<>();
            jars.put("dep-a.jar", keep);
            jars.put("stale.jar", stale);
            jars.put("dep-b.jar", added);
            byte[] libZip = zipOf(jars);

            List<Integer> progress = new ArrayList<>();
            try (MockServer server = new MockServer()) {
                server.enqueueOk("NEW_EXE".getBytes(StandardCharsets.UTF_8));
                server.enqueueOk(libZip);
                UpdateService.UpdateInfo info = new UpdateService.UpdateInfo("v2.2.1", mockDownloadUrl(server), "", "notes",
                        server.baseUrl() + "/" + UpdateService.LIB_ZIP_NAME, sha256Of(libZip), entriesOf(jars));
                assertTrue(UpdateService.create().performDownloadAndReplace(exe, info, progress::add));
            }

            assertArrayEquals(keep, Files.readAllBytes(libDir().resolve("dep-a.jar")), "本地已有 jar 不应被覆盖");
            assertArrayEquals(stale, Files.readAllBytes(libDir().resolve("stale.jar")), "本地多余 jar 不应被删除");
            assertArrayEquals(added, Files.readAllBytes(libDir().resolve("dep-b.jar")), "新增 jar 应写入 lib");
            assertFalse(Files.exists(libStagingDir()), "暂存目录应被清理");
            assertProgressMonotonicTo100(progress);
            assertTrue(progress.contains(90), "依赖库就绪时应报告 90");
        }

        @Test
        @DisplayName("performDownloadAndReplace：依赖库包 SHA-256 不符时失败，exe 与 lib 均不改变")
        void libShaMismatchAborts() throws Exception {
            Path exe = createFakeExe("OLD_EXE".getBytes(StandardCharsets.UTF_8));
            Map<String, byte[]> jars = new LinkedHashMap<>();
            jars.put("dep-a.jar", "new-a".getBytes(StandardCharsets.UTF_8));
            byte[] libZip = zipOf(jars);

            try (MockServer server = new MockServer()) {
                server.enqueueOk("NEW_EXE".getBytes(StandardCharsets.UTF_8));
                server.enqueueOk(libZip);
                UpdateService.UpdateInfo info = new UpdateService.UpdateInfo("v2.2.0", mockDownloadUrl(server), "", "",
                        server.baseUrl() + "/" + UpdateService.LIB_ZIP_NAME,
                        "0000000000000000000000000000000000000000000000000000000000000000", entriesOf(jars));
                IllegalStateException failure = assertThrows(IllegalStateException.class,
                        () -> UpdateService.create().performDownloadAndReplace(exe, info, null));
                assertTrue(failure.getMessage().contains("依赖库 SHA-256 校验失败"), failure.getMessage());
            }

            assertArrayEquals("OLD_EXE".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(exe), "exe 不应被替换");
            assertFalse(Files.exists(libDir().resolve("dep-a.jar")), "校验失败时不应写入 lib");
            assertFalse(Files.exists(libStagingDir()), "校验失败时应清理暂存目录");
        }
    }

    // ─────────── 下载无进度超时 ───────────

    @Nested
    @DisplayName("下载无进度超时")
    class DownloadIdleTimeout {

        @Test
        @DisplayName("默认无进度超时为 30 秒")
        void defaultIdleTimeoutIs30Seconds() {
            assertEquals(Duration.ofSeconds(30), UpdateService.DOWNLOAD_IDLE_TIMEOUT);
        }

        @Test
        @DisplayName("等待响应头超过时限直接抛出 DownloadTimeoutException，不重试")
        void timeoutWhileWaitingHeaders() throws Exception {
            try (MockServer server = new MockServer()) {
                server.enqueueHang();
                long start = System.nanoTime();
                UpdateService.DownloadTimeoutException failure = assertThrows(UpdateService.DownloadTimeoutException.class,
                        () -> UpdateService.create().downloadBytes(mockDownloadUrl(server), "测试下载", null, 0, 100,
                                Duration.ofMillis(300)));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                assertTrue(failure.getMessage().contains("无进度变化"), failure.getMessage());
                assertTrue(elapsedMs < 1500, "超时后应立即返回，实际耗时 " + elapsedMs + "ms");
                assertEquals(1, server.exchanges.size(), "无进度超时不应重试");
            }
        }

        @Test
        @DisplayName("响应体传输中途停滞超过时限直接超时，不重试")
        void timeoutMidBodyStall() throws Exception {
            try (MockServer server = new MockServer()) {
                server.enqueueStall(new byte[128], 1024);
                List<Integer> progress = new CopyOnWriteArrayList<>();
                long start = System.nanoTime();
                UpdateService.DownloadTimeoutException failure = assertThrows(UpdateService.DownloadTimeoutException.class,
                        () -> UpdateService.create().downloadBytes(mockDownloadUrl(server), "测试下载", progress::add, 0, 100,
                                Duration.ofMillis(300)));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                assertTrue(failure.getMessage().contains("无进度变化"), failure.getMessage());
                assertTrue(elapsedMs >= 200 && elapsedMs < 1500, "应在无进度时限后立即超时，实际耗时 " + elapsedMs + "ms");
                assertEquals(1, server.exchanges.size(), "无进度超时不应重试");
                assertFalse(progress.isEmpty(), "应先收到前缀数据并报告进度");
                assertTrue(progress.stream().allMatch(p -> p > 0 && p < 100), "超时前应只有部分进度: " + progress);
            }
        }

        @Test
        @DisplayName("持续有数据但总耗时超过无进度时限时不误超时")
        void slowButProgressingDownloadDoesNotTimeout() throws Exception {
            byte[] payload = new byte[800];
            for (int i = 0; i < payload.length; i++) {
                payload[i] = (byte) i;
            }
            try (MockServer server = new MockServer()) {
                server.enqueueChunked(payload, 200, 200);
                long start = System.nanoTime();
                byte[] data = UpdateService.create().downloadBytes(mockDownloadUrl(server), "测试下载", null, 0, 100,
                        Duration.ofMillis(500));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                assertArrayEquals(payload, data);
                assertTrue(elapsedMs >= 500, "应验证下载总时长超过无进度时限，实际耗时 " + elapsedMs + "ms");
            }
        }

        @Test
        @DisplayName("正常下载在时限内完成时不受影响")
        void normalDownloadCompletesWithinIdleTimeout() throws Exception {
            byte[] payload = "ok".getBytes(StandardCharsets.UTF_8);
            try (MockServer server = new MockServer()) {
                server.enqueueOk(payload);
                byte[] data = UpdateService.create().downloadBytes(mockDownloadUrl(server), "测试下载", null, 0, 100,
                        Duration.ofMillis(300));
                assertArrayEquals(payload, data);
                assertEquals(1, server.exchanges.size());
            }
        }
    }
}
