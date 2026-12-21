package com.omnikit.core;

import com.omnikit.ui.UiConstants;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 在线升级服务：基于 GitHub Releases 的版本检查、下载新 exe / 依赖库并完成替换 + 重启。
 *
 * <p>升级通道约定：</p>
 * <ul>
 *   <li>版本号使用 Git Tag（如 v1.1.0），与 GitHub Release 一一对应</li>
 *   <li>Release 必需资产：{@code OmniKit.exe}（升级目标）、可选的 {@code OmniKit.exe.sha256}（校验文件）</li>
 *   <li>Release 可选资产（依赖库升级通道）：{@code OmniKit-lib.zip}（lib/ 下全部第三方 jar）、
 *       可选的 {@code OmniKit-lib.zip.sha256}（校验文件）与 {@code OmniKit-lib.manifest}（依赖库清单）</li>
 *   <li>Release 的描述正文（body）即版本日志，展示在升级确认框中</li>
 * </ul>
 *
 * <p>更新原理：JAR 嵌入 exe（launch4j dontWrapJar=false），第三方依赖以 {@code lib/} 目录随 exe 发布。
 * 因此一次完整升级包含两部分：</p>
 * <ol>
 *   <li>exe：Windows 允许重命名正在运行的 exe，故将旧 exe 改名为 .old、新 exe 就位；</li>
 *   <li>lib：用清单（jar 名称 + 大小 + SHA-256）与本地 {@code lib/} 逐文件比对，仅当依赖发生变化
 *       （新增依赖、依赖版本变化、依赖被移除）时才下载 {@code OmniKit-lib.zip}。若差异只有新增 jar，
 *       则只写入新增的 jar（不覆盖本地已有 jar、不删除多余 jar）；存在版本变化或移除时才全量同步。
 *       JRE 目录保持不变、无需升级。</li>
 * </ol>
 *
 * <p>exe 与 jar 都可能被杀毒/安全软件或运行中的 JVM 占用：此时降级为延迟替换——启动分离的
 * PowerShell 辅助进程，等本进程退出后完成全部替换并拉起新 exe。</p>
 */
public final class UpdateService {
    
    /**
     * GitHub 仓库 API 前缀（由 UiConstants.GITHUB_ADDR 推导）
     */
    public static final String REPO_API = toRepoApi(UiConstants.GITHUB_ADDR);
    
    /**
     * 最新 Release API
     */
    public static final String LATEST_RELEASE_API = REPO_API + "/releases/latest";
    
    /**
     * 升级源仓库 API 候选（按优先级）：data-sync-client 为历史仓库，omnikit-client 为当前仓库；
     * 前者发布页/Release 不可用时自动回退到后者
     */
    public static final List<String> REPO_API_CANDIDATES = UiConstants.GITHUB_ADDR_CANDIDATES.stream().map(UpdateService::toRepoApi).toList();
    
    /**
     * 自动检查间隔配置键（小时，存于 app_config 表）
     */
    public static final String CONFIG_KEY_CHECK_INTERVAL_HOURS = "update.check.interval.hours";
    
    /**
     * 上次自动检查时间配置键（epoch 毫秒，存于 app_config 表）
     */
    public static final String CONFIG_KEY_LAST_CHECK_TIME = "update.check.last.time";
    
    /**
     * GitHub Token 配置键（存于 app_config 表）
     */
    public static final String CONFIG_KEY_GITHUB_TOKEN = "update.github.token";
    
    /**
     * 自动检查间隔默认值：24 小时
     */
    public static final int DEFAULT_CHECK_INTERVAL_HOURS = 24;
    
    public static final String EXE_NAME = "OmniKit.exe";
    
    /**
     * 第三方依赖目录名（与 exe 同级）
     */
    public static final String LIB_DIR_NAME = "lib";
    
    /**
     * 依赖库升级包资产名：固定命名（不带版本号），客户端按名查找
     */
    public static final String LIB_ZIP_NAME = "OmniKit-lib.zip";
    
    /**
     * 依赖库清单资产名：每行 {@code <jarName>\t<size>\t<sha256>}
     */
    public static final String LIB_MANIFEST_NAME = "OmniKit-lib.manifest";
    
    /**
     * 依赖库暂存目录后缀：先解压到 lib.new，校验通过后再同步进 lib
     */
    private static final String LIB_STAGING_SUFFIX = ".new";
    
    private static final ObjectMapper MAPPER = new ObjectMapper();
    
    /**
     * 单次 API 请求超时（GitHub 网络不佳时需给足时间）
     */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);
    
    /**
     * 下载无进度超时：超过该时长未收到任何数据即判定下载超时（按最近一次收到数据计时，不限制下载总时长）
     */
    static final Duration DOWNLOAD_IDLE_TIMEOUT = Duration.ofSeconds(30);
    
    /**
     * 下载无进度监控调度器（守护线程，避免挂起的下载永久占用连接/线程）
     */
    private static final ScheduledExecutorService DOWNLOAD_WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "omnikit-update-download-watchdog");
        t.setDaemon(true);
        return t;
    });
    
    /**
     * 网络异常自动重试次数（含首次，共尝试 3 次）
     */
    private static final int MAX_ATTEMPTS = 3;
    
    /**
     * 重试间隔基数（毫秒），逐次翻倍：1s、2s
     */
    private static final long RETRY_BACKOFF_MS = 1_000;
    
    /**
     * 下载进度分段（百分比）：
     * <ul>
     *   <li>有依赖库下载：exe 0-40%，依赖库 40-85%，解压完成 90%，替换完成 100%</li>
     *   <li>仅 exe：exe 0-85%，替换完成 100%</li>
     * </ul>
     * 依赖库包通常远大于 exe，因此给它分配更大的进度区间，避免下载期间进度条长时间停滞。
     */
    private static final int PROGRESS_EXE_WITH_LIB_END = 40;
    
    private static final int PROGRESS_EXE_ONLY_END = 85;
    
    private static final int PROGRESS_LIB_END = 85;
    
    private static final int PROGRESS_STAGED_END = 90;
    
    /**
     * 依赖库清单条目：jar 名称、字节大小、SHA-256
     */
    public record LibEntry(String name, long size, String sha256) {
    
    }
    
    /**
     * 本地 lib 与远端清单的差异：新增 / 内容变更 / 远端已移除的 jar。
     *
     * @param added   远端有、本地缺失的 jar
     * @param changed 本地有但大小或 SHA-256 不符的 jar
     * @param removed 本地有、远端已移除的 jar
     */
    public record LibDiff(List<String> added, List<String> changed, List<String> removed) {
        
        public LibDiff {
            added = added == null ? List.of() : List.copyOf(added);
            changed = changed == null ? List.of() : List.copyOf(changed);
            removed = removed == null ? List.of() : List.copyOf(removed);
        }
        
        /** 本地与远端清单完全一致 */
        public boolean isEmpty() {
            return added.isEmpty() && changed.isEmpty() && removed.isEmpty();
        }
        
        /** 仅有新增 jar：可只写入新增项，不覆盖本地已有 jar、不删除多余 jar */
        public boolean isAddOnly() {
            return !added.isEmpty() && changed.isEmpty() && removed.isEmpty();
        }
    }
    
    /**
     * 新版本信息
     *
     * @param version   远端版本号（Tag）
     * @param url       exe 下载地址
     * @param sha256    exe 的 SHA-256（空串表示不校验）
     * @param notes     版本日志
     * @param libUrl    依赖库包下载地址（空串表示本次无依赖库升级）
     * @param libSha256 依赖库包的 SHA-256（空串表示不校验）
     * @param libEntries 依赖库清单（空表示无法判断依赖库是否需要升级）
     * @param libUpdateRequired 检查阶段本地 lib 与远端清单是否存在差异（实际下载前仍会重新比对）
     */
    public record UpdateInfo(String version, String url, String sha256, String notes, String libUrl, String libSha256,
            List<LibEntry> libEntries, boolean libUpdateRequired) {
        
        public UpdateInfo {
            libUrl = libUrl == null ? "" : libUrl;
            libSha256 = libSha256 == null ? "" : libSha256;
            libEntries = libEntries == null ? List.of() : List.copyOf(libEntries);
        }
        
        /**
         * 仅 exe 的升级信息（旧调用方兼容）
         */
        public UpdateInfo(String version, String url, String sha256, String notes) {
            this(version, url, sha256, notes, "", "", List.of(), false);
        }

        /**
         * 兼容旧调用方：带有依赖库资产时默认需要更新依赖库（实际下载前仍会按本地 lib 再次比对）
         */
        public UpdateInfo(String version, String url, String sha256, String notes, String libUrl, String libSha256,
                List<LibEntry> libEntries) {
            this(version, url, sha256, notes, libUrl, libSha256, libEntries, true);
        }
        
        /**
         * 本次升级是否携带可用的依赖库升级包
         */
        public boolean hasLibAsset() {
            return !libUrl.isBlank() && !libEntries.isEmpty();
        }

        /**
         * 本次升级是否需要下载依赖库升级包：仅当本地 lib 与远端清单存在差异时为 true
         */
        public boolean hasLibUpdate() {
            return hasLibAsset() && libUpdateRequired;
        }
    }
    
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(20))
            .build();
    
    private UpdateService() {
    }
    
    public static UpdateService create() {
        return new UpdateService();
    }
    
    /**
     * 发送 HTTP 请求，网络类异常（超时 / 连接重置 / DNS 失败等 IOException）自动重试，业务错误（404 等）不重试。
     *
     * @param what    请求描述，用于日志
     * @param timeout 单次请求超时
     */
    private <T> HttpResponse<T> sendWithRetry(HttpRequest.Builder requestBuilder, HttpResponse.BodyHandler<T> bodyHandler, Duration timeout,
            String what) throws Exception {
        Exception lastFailure = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpRequest request = requestBuilder.timeout(timeout).GET().build();
                return http.send(request, bodyHandler);
            } catch (java.io.IOException e) {
                lastFailure = e;
                if (attempt < MAX_ATTEMPTS) {
                    long backoff = RETRY_BACKOFF_MS * (1L << (attempt - 1));
                    logUpdate(what + " 第 " + attempt + "/" + MAX_ATTEMPTS + " 次请求失败（" + e.getClass().getSimpleName() + ": " + e.getMessage()
                            + "），" + backoff + "ms 后重试");
                    try {
                        Thread.sleep(backoff);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                } else {
                    logUpdate(what + " 重试 " + MAX_ATTEMPTS + " 次均失败: " + e);
                }
            }
        }
        throw lastFailure;
    }
    
    /**
     * 获取自动检查间隔（小时）。优先级：启动参数 -Domnikit.update.intervalHours &gt; app_config 配置 &gt; 默认 24。 配置为 0 表示每次启动都检查。
     */
    public static int getCheckIntervalHours() {
        String prop = System.getProperty("omnikit.update.intervalHours");
        if (prop != null) {
            try {
                return Integer.parseInt(prop.trim());
            } catch (NumberFormatException ignored) {
                // 参数非法则继续走配置
            }
        }
        return com.omnikit.util.SQLiteConfigUtil.getInstance().getIntAppConfig(CONFIG_KEY_CHECK_INTERVAL_HOURS, DEFAULT_CHECK_INTERVAL_HOURS);
    }
    
    /**
     * 判断是否满足自动检查条件：距上次检查超过 N 小时（N 可配置，默认 24，0 表示总是检查）。 手动点击「检查更新」不受此限制。
     */
    public static boolean shouldAutoCheck() {
        int intervalHours = getCheckIntervalHours();
        if (intervalHours <= 0) {
            return true;
        }
        String last = com.omnikit.util.SQLiteConfigUtil.getInstance().getAppConfig(CONFIG_KEY_LAST_CHECK_TIME, "");
        long lastMillis;
        try {
            lastMillis = Long.parseLong(last.trim());
        } catch (NumberFormatException e) {
            // 无记录，视为从未检查过
            return true;
        }
        return System.currentTimeMillis() - lastMillis >= intervalHours * 3600_000L;
    }
    
    /**
     * 获取 GitHub Token，用于 API 认证（提高速率限制）。 优先级：启动参数 -Domnikit.update.githubToken &gt; app_config 表 &gt; version.properties 默认值
     */
    public static String getGitHubToken() {
        // 1. 启动参数优先
        String prop = System.getProperty("omnikit.update.githubToken");
        if (prop != null && !prop.isBlank()) {
            return prop.trim();
        }
        // 2. app_config 表
        String dbToken = com.omnikit.util.SQLiteConfigUtil.getInstance().getAppConfig(CONFIG_KEY_GITHUB_TOKEN, "");
        if (!dbToken.isBlank()) {
            return dbToken.trim();
        }
        // 3. version.properties 默认值（构建时注入）
        try (java.io.InputStream is = UpdateService.class.getClassLoader().getResourceAsStream("version.properties")) {
            if (is != null) {
                java.util.Properties props = new java.util.Properties();
                props.load(is);
                String token = props.getProperty("github.token", "");
                if (!token.isBlank() && !"${githubToken}".equals(token)) {
                    return token.trim();
                }
            }
        } catch (java.io.IOException ignored) {
        }
        return "";
    }
    
    /**
     * 记录本次检查时间（每次实际检查后调用）。
     */
    public static void markChecked() {
        com.omnikit.util.SQLiteConfigUtil.getInstance().setAppConfig(CONFIG_KEY_LAST_CHECK_TIME, String.valueOf(System.currentTimeMillis()));
    }
    
    /**
     * GitHub 仓库页面地址转 API 前缀（https://github.com/a/b → https://api.github.com/repos/a/b）
     */
    static String toRepoApi(String githubAddr) {
        return githubAddr.replace("https://github.com/", "https://api.github.com/repos/");
    }
    
    /**
     * 仓库地址转 owner/repo（https://github.com/a/b → a/b）
     */
    private static String repoSlug(String githubAddr) {
        return githubAddr.replace("https://github.com/", "").replaceAll("/+$", "");
    }
    
    /**
     * 资产地址候选：原地址优先，其余包含其他升级源仓库段的地址依次追加。
     * 用于主仓库（data-sync-client）资产下载不了时自动改用备选仓库（omnikit-client）的同名资产；
     * 非 GitHub 仓库路径（如本地测试服务、其他镜像）只返回原地址。
     */
    static List<String> repoUrlCandidates(String url) {
        List<String> candidates = new ArrayList<>();
        if (url == null || url.isBlank()) {
            return candidates;
        }
        candidates.add(url);
        for (String addr : UiConstants.GITHUB_ADDR_CANDIDATES) {
            String slug = "/" + repoSlug(addr) + "/";
            if (!url.contains(slug)) {
                continue;
            }
            for (String other : UiConstants.GITHUB_ADDR_CANDIDATES) {
                String alt = url.replace(slug, "/" + repoSlug(other) + "/");
                if (!alt.equals(url) && !candidates.contains(alt)) {
                    candidates.add(alt);
                }
            }
        }
        return candidates;
    }
    
    /**
     * 查询 GitHub 最新 Release。
     * <p>升级源按 {@link #REPO_API_CANDIDATES} 顺序尝试：历史仓库 data-sync-client 尚未发布 Release、
     * 仓库被删除/改名或网络不可达时，自动回退到当前仓库 omnikit-client。</p>
     * 注意：GitHub API 匿名限额为每 IP 60 次/小时，足够手动+启动检查使用。
     */
    public UpdateInfo checkForUpdate() throws Exception {
        List<String> failures = new ArrayList<>();
        for (int i = 0; i < REPO_API_CANDIDATES.size(); i++) {
            String repoApi = REPO_API_CANDIDATES.get(i);
            try {
                UpdateInfo info = checkForUpdate(repoApi);
                if (i > 0) {
                    logUpdate("升级源已回退到 " + repoApi);
                }
                return info;
            } catch (Exception e) {
                String name = repoApi.substring(repoApi.lastIndexOf('/') + 1);
                failures.add(name + "（" + e.getMessage() + "）");
                logUpdate("升级源 " + repoApi + " 不可用: " + e);
            }
        }
        throw new IllegalStateException("所有升级源均查询失败：" + String.join("；", failures));
    }
    
    /**
     * 查询指定仓库 API 前缀的最新 Release。
     *
     * @param repoApi 仓库 API 前缀（如 {@code https://api.github.com/repos/wp2code/omnikit-client}）
     */
    UpdateInfo checkForUpdate(String repoApi) throws Exception {
        String latestReleaseApi = repoApi + "/releases/latest";
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(URI.create(latestReleaseApi)).header("Accept", "application/vnd.github+json")
                .header("User-Agent", "OmniKit-Updater");
        // 添加 Authorization 头（如果配置了 token）
        String token = getGitHubToken();
        if (!token.isBlank()) {
            requestBuilder.header("Authorization", "Bearer " + token);
        }
        HttpResponse<String> response = sendWithRetry(requestBuilder, HttpResponse.BodyHandlers.ofString(), REQUEST_TIMEOUT, "查询最新 Release");
        if (response.statusCode() == 404) {
            throw new IllegalStateException("GitHub 上尚未发布任何 Release");
        }
        if (response.statusCode() != 200) {
            throw new IllegalStateException("GitHub API 请求失败，HTTP " + response.statusCode());
        }
        JsonNode release = MAPPER.readTree(response.body());
        String version = release.path("tag_name").asText("");
        if (version.isBlank()) {
            throw new IllegalStateException("Release 缺少 tag_name");
        }
        
        // 定位 exe / 依赖库相关资产下载地址
        String exeUrl = null;
        String sha256AssetUrl = null;
        String libUrl = null;
        String libSha256AssetUrl = null;
        String libManifestUrl = null;
        for (JsonNode asset : release.path("assets")) {
            String name = asset.path("name").asText();
            String url = asset.path("browser_download_url").asText();
            if (EXE_NAME.equals(name)) {
                exeUrl = url;
            } else if ((EXE_NAME + ".sha256").equals(name)) {
                sha256AssetUrl = url;
            } else if (LIB_ZIP_NAME.equals(name)) {
                libUrl = url;
            } else if ((LIB_ZIP_NAME + ".sha256").equals(name)) {
                libSha256AssetUrl = url;
            } else if (LIB_MANIFEST_NAME.equals(name)) {
                libManifestUrl = url;
            }
        }
        if (exeUrl == null) {
            throw new IllegalStateException("Release " + version + " 未附带 " + EXE_NAME + " 资产");
        }
        
        // 读取 exe 校验文件内容（若提供）
        String sha256 = sha256AssetUrl == null ? "" : parseSha256Asset(readTextAsset(sha256AssetUrl, "SHA-256 校验文件"));
        
        // 依赖库升级通道：需同时提供清单与升级包，缺任一则本次仅升级 exe（兼容旧 Release）
        List<LibEntry> libEntries = libManifestUrl == null ? List.of() : parseLibManifest(readTextAsset(libManifestUrl, "依赖库清单"));
        String libSha256 = "";
        boolean libUpdateRequired = false;
        if (libUrl == null || libEntries.isEmpty()) {
            if (libUrl != null || libManifestUrl != null) {
                logUpdate("依赖库清单或升级包不完整（清单 " + libEntries.size() + " 项），本次仅升级 exe");
            }
            libUrl = null;
            libEntries = List.of();
        } else {
            // 先与本地 lib 比对：只有第三方依赖包实际发生变化时才需要下载依赖库升级包
            Path exe = currentExePath();
            if (exe != null) {
                Path libDir = exe.getParent().resolve(LIB_DIR_NAME);
                LibDiff diff = diffLib(libDir, libEntries);
                libUpdateRequired = !diff.isEmpty();
                if (!libUpdateRequired) {
                    logUpdate("本地依赖库与远端清单一致（" + libEntries.size() + " 个 jar），本次升级不下载依赖库");
                }
            } else {
                // 无法定位当前 exe/lib（如开发环境）：保留资产信息，实际下载前仍会按本地 lib 再比对
                libUpdateRequired = true;
            }
            // 无论本次是否需要更新依赖库都读取校验文件：体积很小，且可避免检查后本地 lib 发生变化时无校验下载
            if (libSha256AssetUrl != null) {
                libSha256 = parseSha256Asset(readTextAsset(libSha256AssetUrl, "依赖库校验文件"));
            }
        }
        return new UpdateInfo(version, exeUrl, sha256, release.path("body").asText(""), libUrl == null ? "" : libUrl,
                libSha256, libEntries, libUpdateRequired);
    }
    
    /**
     * 读取 Release 中的文本资产（校验文件 / 依赖库清单）。失败不阻断升级，仅记录日志并返回空串。
     * 主仓库资产不可用时自动重试备选仓库路径。
     */
    private String readTextAsset(String url, String what) {
        for (String candidate : repoUrlCandidates(url)) {
            try {
                HttpResponse<String> response = sendWithRetry(HttpRequest.newBuilder(URI.create(candidate)), HttpResponse.BodyHandlers.ofString(),
                        REQUEST_TIMEOUT, "读取 " + what);
                if (response.statusCode() == 200) {
                    return response.body();
                }
                logUpdate(what + "获取失败（HTTP " + response.statusCode() + "）: " + candidate);
            } catch (Exception e) {
                logUpdate(what + "获取失败: " + e);
            }
        }
        logUpdate(what + "获取失败，本次更新将跳过对应步骤");
        return "";
    }
    
    /**
     * 解析校验文件：兼容 "<hex>  OmniKit.exe" 与纯 hex 两种格式
     */
    static String parseSha256Asset(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        return body.trim().split("\\s+")[0].toLowerCase();
    }
    
    /**
     * 解析依赖库清单：每行 {@code <jarName>\t<size>\t<sha256>}，非法行与不安全文件名忽略。
     */
    static List<LibEntry> parseLibManifest(String text) {
        List<LibEntry> entries = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return entries;
        }
        for (String line : text.split("\\R")) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 3 || !isSafeJarName(parts[0])) {
                continue;
            }
            try {
                entries.add(new LibEntry(parts[0], Long.parseLong(parts[1]), parts[2].toLowerCase()));
            } catch (NumberFormatException ignored) {
                // 大小非法视为损坏行，跳过
            }
        }
        return entries;
    }
    
    /**
     * 仅接受 lib 根目录下的 .jar 文件名，防止清单/压缩包内的路径穿越写入任意位置
     */
    private static boolean isSafeJarName(String name) {
        return name != null && name.endsWith(".jar") && name.indexOf('/') < 0 && name.indexOf('\\') < 0 && !name.contains("..");
    }
    
    /**
     * 判断远端版本是否高于本地版本（按数字段逐段比较，忽略 "v" 前缀）。
     */
    public static boolean isNewerVersion(String remote, String local) {
        int[] a = parseVersion(remote);
        int[] b = parseVersion(local);
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            if (x != y) {
                return x > y;
            }
        }
        return false;
    }
    
    private static int[] parseVersion(String version) {
        String cleaned = version == null ? "" : version.trim().replaceFirst("^[vV]", "");
        String[] parts = cleaned.split("[^0-9]+");
        int[] result = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                result[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                result[i] = 0;
            }
        }
        return result;
    }
    
    /**
     * 定位当前运行的 OmniKit.exe： 优先从 JVM 可执行文件路径向上找（launch4j 捆绑 JRE 时路径为 &lt;app&gt;/jre/bin/javaw.exe）， 再从工作目录向上找。开发环境（gradlew run / java -jar）找不到时返回
     * null。
     */
    public Path currentExePath() {
        Path javaPath = ProcessHandle.current().info().command().map(Path::of).orElse(null);
        if (javaPath != null) {
            Path dir = javaPath.getParent();
            while (dir != null) {
                Path exe = dir.resolve(EXE_NAME);
                if (Files.isRegularFile(exe)) {
                    return exe;
                }
                dir = dir.getParent();
            }
        }
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            Path exe = dir.resolve(EXE_NAME);
            if (Files.isRegularFile(exe)) {
                return exe;
            }
            dir = dir.getParent();
        }
        return null;
    }
    
    /**
     * 下载新版本 exe（及依赖库），校验后替换并重启。 成功时本方法不会返回（进程退出）。
     *
     * @param progress 下载进度回调（0-100，可为 null）
     */
    public void downloadAndApply(UpdateInfo info, IntConsumer progress) throws Exception {
        Path exe = currentExePath();
        if (exe == null) {
            throw new IllegalStateException("未找到 " + EXE_NAME + "（当前非 exe 方式运行），请手动下载更新：" + info.url());
        }
        logUpdate("开始更新 " + UiConstants.VERSION + " -> " + info.version() + "，当前 exe: " + exe);
        logUpdate("下载地址 " + info.url());
        if (info.hasLibUpdate()) {
            logUpdate("本次更新包含依赖库变更（清单 " + info.libEntries().size() + " 个 jar），将下载依赖库升级包: " + info.libUrl());
        } else if (info.hasLibAsset()) {
            logUpdate("本地依赖库与远端清单一致，本次仅升级 exe，不下载依赖库");
        }
        // 仅执行下载 + 校验 + 替换（不含重启），便于单元测试覆盖
        boolean inPlace = performDownloadAndReplace(exe, info, progress);

        if (!inPlace) {
            // 延迟替换模式：exe / 依赖库被占用，辅助脚本会在本进程退出后完成替换并拉起新 exe
            logUpdate("exe 或依赖库被占用，已安排延迟替换：本进程退出后由辅助脚本完成更新与重启");
            System.exit(0);
            return;
        }

        // 4. 启动新版本并退出当前进程
        Path dir = exe.getParent();
        logUpdate("更新就位，开始重启: " + exe);
        if (!restartApplication(dir)) {
            // 更新已完成（新 exe 已就位），仅自动重启失败：提示用户手动启动，不能回滚
            throw new RestartException("新版本已更新完成，但自动重启失败，请关闭当前窗口后手动启动 " + EXE_NAME);
        }
        // 给新进程完成 JVM 初始化的时间，避免旧进程过早退出影响其启动
        try {
            Thread.sleep(1500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        System.exit(0);
    }

    /**
     * 下载 + SHA-256 校验 + 原子替换（exe 与可选的依赖库）。包级可见，便于 {@code UpdateServiceUpgradeTest} 直接驱动测试
     * 而不触发 {@link #restartApplication(Path)} / {@link System#exit(int)}。
     *
     * @param exe      当前 exe 路径（待替换目标）
     * @param info     远端版本信息
     * @param progress 下载进度回调（0-100，可为 null）
     * @return {@code true} 表示新 exe（及依赖库）已就地替换完成（调用方可直接重启）；
     *         {@code false} 表示 exe / jar 被安全软件等占用、已转为延迟替换模式
     *         （辅助脚本会在本进程退出后完成替换并拉起新 exe，调用方直接退出即可）
     */
    boolean performDownloadAndReplace(Path exe, UpdateInfo info, IntConsumer progress) throws Exception {
        Path dir = exe.getParent();
        Path newFile = dir.resolve(EXE_NAME + ".new");
        Path oldFile = dir.resolve(EXE_NAME + ".old");
        Path libDir = dir.resolve(LIB_DIR_NAME);
        Path libStaging = dir.resolve(LIB_DIR_NAME + LIB_STAGING_SUFFIX);

        // 0. 预先分析依赖库差异：进度分段依赖本次是否需要下载依赖库
        LibDiff diff = info.hasLibAsset() ? diffLib(libDir, info.libEntries()) : null;
        boolean addOnly = diff != null && diff.isAddOnly();
        boolean needLib = diff != null && !diff.isEmpty();
        int exeEnd = needLib ? PROGRESS_EXE_WITH_LIB_END : PROGRESS_EXE_ONLY_END;

        // 1. 下载 exe：按 Content-Length 报告真实进度（0 → exeEnd）
        byte[] data = downloadBytes(info.url(), "下载新版本 exe", progress, 0, exeEnd);
        try {
            Files.write(newFile, data);
        } catch (java.io.IOException e) {
            Files.deleteIfExists(newFile);
            logUpdate("写入新版本失败: " + e);
            throw e;
        }

        // 2. exe SHA-256 校验（Release 提供 .sha256 资产时）
        if (!info.sha256().isBlank()) {
            String actual = sha256Hex(newFile);
            if (!actual.equalsIgnoreCase(info.sha256())) {
                Files.deleteIfExists(newFile);
                throw new IllegalStateException("SHA-256 校验失败：期望 " + info.sha256() + "，实际 " + actual);
            }
        }

        // 3. 依赖库：真实进度 exeEnd → 85，解压完成 90；仅有新增 jar 时只写入新增项，
        //    存在版本变化或移除时才全量同步；先解压到 lib.new 暂存目录，校验通过后再同步
        Path stagedLib = null;
        if (needLib) {
            if (addOnly) {
                logUpdate("检测到 " + diff.added().size() + " 个新增 jar，本次仅更新新增 jar（不覆盖/删除已有 jar）："
                        + String.join(", ", diff.added()));
            } else {
                logUpdate("依赖库发生变化（新增 " + diff.added().size() + " / 变更 " + diff.changed().size()
                        + " / 移除 " + diff.removed().size() + "），本次全量同步");
            }
            try {
                stagedLib = downloadAndStageLib(dir, info, progress, exeEnd, addOnly ? Set.copyOf(diff.added()) : null);
            } catch (Exception e) {
                // 依赖库阶段失败则不再进入替换流程，清理已下载的 exe.new 与暂存目录，旧版本保持可用
                Files.deleteIfExists(newFile);
                deleteRecursively(libStaging);
                throw e;
            }
        } else {
            if (info.hasLibAsset()) {
                logUpdate("依赖库与远端清单一致，本次跳过依赖库升级");
            } else {
                logUpdate("本次 Release 未提供依赖库清单/升级包，仅升级 exe");
            }
            if (progress != null) {
                progress.accept(PROGRESS_STAGED_END);
            }
        }

        // 4. 依赖库就地同步：先于 exe 替换，保证新 exe 启动时看到的已是新依赖；
        //    增量模式下新增 jar 未被本地进程占用，不会删除已有 jar；全量模式 jar 被占用则降级为延迟同步
        if (stagedLib != null && !syncLibInPlace(libDir, stagedLib, !addOnly)) {
            logUpdate("依赖库文件被占用，转为延迟升级：本进程退出后由辅助进程完成依赖库同步与重启");
            scheduleDeferredSwap(dir, exe, newFile, oldFile, libStaging,
                    addOnly ? diff.added() : info.libEntries().stream().map(LibEntry::name).toList(), !addOnly);
            return false;
        }

        // 5. 替换 exe：正在运行的 exe 允许重命名，但不允许覆盖/删除；
        //    杀毒/安全软件以独占句柄打开 exe 时连重命名也会被拒（共享冲突），
        //    先多次重试规避瞬时锁定，仍失败则降级为延迟替换
        try {
            Files.deleteIfExists(oldFile);
        } catch (java.io.IOException e) {
            // 遗留 .old 被占用不致命，继续尝试带替换的改名
            logUpdate("清理遗留 .old 失败（继续尝试替换）: " + e);
        }
        if (!renameExeToOldWithRetry(exe, oldFile)) {
            logUpdate("当前 exe 被占用无法改名，转为延迟替换模式");
            scheduleDeferredSwap(dir, exe, newFile, oldFile, null, List.of());
            return false;
        }
        try {
            Files.move(newFile, exe, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            // 替换失败则回滚，保证旧版本可用
            Files.move(oldFile, exe, StandardCopyOption.REPLACE_EXISTING);
            throw e;
        }
        if (progress != null) {
            progress.accept(100);
        }
        return true;
    }

    /**
     * 下载二进制资产到内存（含重试、空响应与长度校验）。
     * <p>下载前会把 GitHub 资产地址展开为候选列表：主仓库（data-sync-client）地址失败时
     * 自动改用备选仓库（omnikit-client）的同名资产地址。</p>
     *
     * @param what 日志中的动作描述
     */
    private byte[] downloadBytes(String url, String what) throws Exception {
        return downloadBytes(url, what, null, 0, 100);
    }
    
    /**
     * 下载二进制资产到内存，并在接收过程中按 [fromPct, toPct] 区间报告真实下载进度。
     */
    private byte[] downloadBytes(String url, String what, IntConsumer progress, int fromPct, int toPct) throws Exception {
        return downloadBytes(url, what, progress, fromPct, toPct, DOWNLOAD_IDLE_TIMEOUT);
    }
    
    /**
     * 下载二进制资产，支持指定无进度超时时长（包级可见，便于测试注入较短超时）。
     * 超过 idleTimeout 未收到任何数据即直接超时，不重试、不切换备选地址。
     */
    byte[] downloadBytes(String url, String what, IntConsumer progress, int fromPct, int toPct, Duration idleTimeout) throws Exception {
        IntConsumer safeProgress = monotonicProgress(progress);
        Exception lastFailure = null;
        List<String> candidates = repoUrlCandidates(url);
        for (int i = 0; i < candidates.size(); i++) {
            String candidate = candidates.get(i);
            try {
                return downloadBytesOnce(candidate, what, safeProgress, fromPct, toPct, idleTimeout);
            } catch (DownloadTimeoutException e) {
                // 无进度超时直接终止：不再重试，也不再尝试备选地址，避免继续等待
                logUpdate(what + " 失败（" + candidate + "）: " + e.getMessage() + "，已终止下载");
                throw e;
            } catch (Exception e) {
                lastFailure = e;
                if (i < candidates.size() - 1) {
                    logUpdate(what + " 失败（" + candidate + "）: " + e.getMessage() + "，改用备选地址 " + candidates.get(i + 1));
                }
            }
        }
        throw lastFailure != null ? lastFailure : new IllegalStateException(what + " 失败");
    }
    
    /**
     * 包装进度回调：网络重试或切换候选地址时进度不倒退。
     */
    private static IntConsumer monotonicProgress(IntConsumer delegate) {
        if (delegate == null) {
            return null;
        }
        AtomicInteger max = new AtomicInteger(-1);
        return value -> {
            int prev;
            while (value > (prev = max.get())) {
                if (max.compareAndSet(prev, value)) {
                    delegate.accept(value);
                    break;
                }
            }
        };
    }
    
    /**
     * 单次下载：发送请求并校验状态码、响应体非空、Content-Length 一致。
     */
    private byte[] downloadBytesOnce(String url, String what, IntConsumer progress, int fromPct, int toPct, Duration idleTimeout)
            throws Exception {
        HttpResponse<byte[]> response = sendDownloadWithRetry(url, what, progress, fromPct, toPct, idleTimeout);
        if (response.statusCode() != 200) {
            throw new IllegalStateException("下载失败，HTTP " + response.statusCode());
        }
        byte[] data = response.body();
        if (data == null || data.length == 0) {
            // ofByteArray 收到空响应体通常是 GitHub 防爬或网络中间设备拦截，直接抛出由外层处理
            throw new java.io.IOException("下载失败，响应体为空（可能被网络拦截）");
        }
        long expected = response.headers().firstValueAsLong("Content-Length").orElse(0L);
        if (expected > 0 && data.length != expected) {
            // 防止下载不完整时把损坏文件留给后续步骤
            throw new java.io.IOException("下载不完整，期望 " + expected + " 字节，实际收到 " + data.length + " 字节");
        }
        return data;
    }
    
    /**
     * 带网络异常重试的下载请求；无进度超时直接抛出，不参与重试。
     */
    private HttpResponse<byte[]> sendDownloadWithRetry(String url, String what, IntConsumer progress, int fromPct, int toPct,
            Duration idleTimeout) throws Exception {
        Exception lastFailure = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return sendDownloadOnce(url, what, progress, fromPct, toPct, idleTimeout);
            } catch (DownloadTimeoutException e) {
                throw e;
            } catch (java.io.IOException e) {
                lastFailure = e;
                if (attempt < MAX_ATTEMPTS) {
                    long backoff = RETRY_BACKOFF_MS * (1L << (attempt - 1));
                    logUpdate(what + " 第 " + attempt + "/" + MAX_ATTEMPTS + " 次请求失败（" + e.getClass().getSimpleName() + ": "
                            + e.getMessage() + "），" + backoff + "ms 后重试");
                    try {
                        Thread.sleep(backoff);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                } else {
                    logUpdate(what + " 重试 " + MAX_ATTEMPTS + " 次均失败: " + e);
                }
            }
        }
        throw lastFailure;
    }
    
    /**
     * 发送单次下载请求并启用无进度看门狗：等待响应头及接收响应体期间，
     * 超过 idleTimeout 未收到任何数据即主动终止并抛出 {@link DownloadTimeoutException}。
     */
    private HttpResponse<byte[]> sendDownloadOnce(String url, String what, IntConsumer progress, int fromPct, int toPct,
            Duration idleTimeout) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).header("Accept", "application/octet-stream")
                .header("User-Agent", "OmniKit-Updater").GET().build();
        AtomicLong lastActivityNanos = new AtomicLong(System.nanoTime());
        AtomicReference<DownloadTimeoutException> timeoutRef = new AtomicReference<>();
        AtomicReference<ProgressBodySubscriber> subscriberRef = new AtomicReference<>();
        CompletableFuture<HttpResponse<byte[]>> responseFuture = http.sendAsync(request, responseInfo -> {
            ProgressBodySubscriber subscriber = new ProgressBodySubscriber(responseInfo, progress, fromPct, toPct,
                    lastActivityNanos);
            // 响应头到达视为一次有效进展，正文阶段重新计算无进度时限（避免连接/重定向耗时挤占正文窗口）
            lastActivityNanos.set(System.nanoTime());
            subscriberRef.set(subscriber);
            DownloadTimeoutException timeout = timeoutRef.get();
            if (timeout != null) {
                subscriber.abort(timeout);
            }
            return subscriber;
        });
        long idleTimeoutNanos = idleTimeout.toNanos();
        long checkIntervalMs = Math.max(10L, Math.min(250L, idleTimeout.toMillis() / 4));
        ScheduledFuture<?> watchdog = DOWNLOAD_WATCHDOG.scheduleAtFixedRate(() -> {
            if (responseFuture.isDone() || System.nanoTime() - lastActivityNanos.get() < idleTimeoutNanos) {
                return;
            }
            DownloadTimeoutException timeout = new DownloadTimeoutException(
                    what + " 超时：超过 " + formatIdleTimeout(idleTimeout) + " 无进度变化");
            if (!timeoutRef.compareAndSet(null, timeout)) {
                return;
            }
            ProgressBodySubscriber subscriber = subscriberRef.get();
            try {
                if (subscriber != null) {
                    subscriber.abort(timeout);
                }
            } finally {
                responseFuture.cancel(true);
            }
        }, checkIntervalMs, checkIntervalMs, TimeUnit.MILLISECONDS);
        try {
            return responseFuture.get();
        } catch (InterruptedException e) {
            responseFuture.cancel(true);
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException | CancellationException e) {
            DownloadTimeoutException timeout = timeoutRef.get();
            if (timeout != null) {
                throw timeout;
            }
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw e;
        } finally {
            watchdog.cancel(false);
        }
    }
    
    private static String formatIdleTimeout(Duration timeout) {
        long millis = timeout.toMillis();
        if (millis >= 1000 && millis % 1000 == 0) {
            return (millis / 1000) + " 秒";
        }
        return millis + " 毫秒";
    }
    
    /**
     * 带无进度活性追踪的 byte[] BodySubscriber：沿用 ofByteArray 避免 HTTP/2 重定向场景下的
     * "IOException: closed"，收到数据时刷新 lastActivityNanos，并由看门狗在长时间无进度时强制终止。
     */
    private static final class ProgressBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        
        private final IntConsumer progress;
        
        private final int fromPct;
        
        private final int toPct;
        
        private final long total;
        
        private final AtomicLong lastActivityNanos;
        
        private final AtomicBoolean aborted = new AtomicBoolean();
        
        private volatile Flow.Subscription subscription;
        
        private long received;
        
        ProgressBodySubscriber(HttpResponse.ResponseInfo responseInfo, IntConsumer progress, int fromPct, int toPct,
                AtomicLong lastActivityNanos) {
            this.progress = progress;
            this.fromPct = fromPct;
            this.toPct = toPct;
            this.total = responseInfo.headers().firstValueAsLong("Content-Length").orElse(0L);
            this.lastActivityNanos = lastActivityNanos;
        }
        
        @Override
        public java.util.concurrent.CompletionStage<byte[]> getBody() {
            return delegate.getBody();
        }
        
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (aborted.get()) {
                subscription.cancel();
                return;
            }
            delegate.onSubscribe(subscription);
        }
        
        @Override
        public void onNext(List<ByteBuffer> item) {
            if (aborted.get()) {
                return;
            }
            long added = 0;
            for (ByteBuffer buffer : item) {
                added += buffer.remaining();
            }
            if (added > 0) {
                received += added;
                lastActivityNanos.set(System.nanoTime());
            }
            delegate.onNext(item);
            if (progress != null && total > 0 && toPct > fromPct && added > 0) {
                long scaled = (long) (toPct - fromPct) * received / total;
                progress.accept(fromPct + (int) Math.min(toPct - fromPct, scaled));
            }
        }
        
        @Override
        public void onError(Throwable throwable) {
            if (!aborted.get()) {
                delegate.onError(throwable);
            }
        }
        
        @Override
        public void onComplete() {
            if (!aborted.get()) {
                delegate.onComplete();
            }
        }
        
        void abort(DownloadTimeoutException timeout) {
            if (!aborted.compareAndSet(false, true)) {
                return;
            }
            Flow.Subscription current = subscription;
            if (current != null) {
                try {
                    current.cancel();
                } catch (RuntimeException ignored) {
                    // 取消失败仍继续通知 delegate，避免等待线程无法结束
                }
            }
            try {
                delegate.onError(timeout);
            } catch (RuntimeException ignored) {
                // delegate 已完成（如正常结束瞬间超时）时忽略
            }
        }
    }
    
    /**
     * 下载超时异常：超过无进度时限未收到数据时抛出；不做重试与备选地址回退。
     */
    static final class DownloadTimeoutException extends java.io.IOException {
        
        DownloadTimeoutException(String message) {
            super(message);
        }
    }

    /**
     * 比对本地 lib 与远端清单，分类出新增、内容变更与远端已移除的 jar。
     *
     * @param libDir 本地 lib 目录（可能不存在）
     * @param remote 远端依赖库清单
     */
    static LibDiff diffLib(Path libDir, List<LibEntry> remote) {
        if (remote == null || remote.isEmpty()) {
            return new LibDiff(List.of(), List.of(), List.of());
        }
        List<String> added = new ArrayList<>();
        List<String> changed = new ArrayList<>();
        Set<String> remoteNames = new HashSet<>();
        for (LibEntry entry : remote) {
            if (!isSafeJarName(entry.name())) {
                continue;
            }
            remoteNames.add(entry.name());
            Path local = libDir.resolve(entry.name());
            if (!Files.isRegularFile(local)) {
                added.add(entry.name());
                continue;
            }
            try {
                if (Files.size(local) != entry.size()
                        || (!entry.sha256().isBlank() && !sha256Hex(local).equalsIgnoreCase(entry.sha256()))) {
                    changed.add(entry.name());
                }
            } catch (Exception e) {
                // 无法读取（被占用/权限）时按内容变更处理，触发全量修复
                changed.add(entry.name());
            }
        }
        List<String> removed = new ArrayList<>();
        if (Files.isDirectory(libDir)) {
            try (Stream<Path> stream = Files.list(libDir)) {
                stream.map(path -> path.getFileName().toString())
                        .filter(UpdateService::isSafeJarName)
                        .filter(name -> !remoteNames.contains(name))
                        .forEach(removed::add);
            } catch (java.io.IOException e) {
                // 无法列举时忽略，按无移除处理
            }
        }
        return new LibDiff(added, changed, removed);
    }
    
    /**
     * 判断本地 lib 是否需要升级：远端清单中的 jar 缺失、大小或 SHA-256 不符，
     * 或本地存在远端已移除的多余 jar。
     */
    static boolean needsLibUpdate(Path libDir, List<LibEntry> remote) {
        return !diffLib(libDir, remote).isEmpty();
    }

    /**
     * 下载依赖库升级包、校验 SHA-256 并解压到暂存目录 {@code lib.new}，下载过程报告真实进度。
     *
     * @param fromPct  下载进度区间起点（通常为 exe 下载终点）
     * @param onlyJars 仅解压这些 jar（增量更新时为新增 jar 名）；为 null 时解压全部
     * @return 暂存目录（已包含本次待同步 jar）
     */
    Path downloadAndStageLib(Path dir, UpdateInfo info, IntConsumer progress, int fromPct, Set<String> onlyJars) throws Exception {
        Path staging = dir.resolve(LIB_DIR_NAME + LIB_STAGING_SUFFIX);
        deleteRecursively(staging);
        byte[] data = downloadBytes(info.libUrl(), "下载依赖库升级包", progress, fromPct, PROGRESS_LIB_END);
        if (!info.libSha256().isBlank()) {
            String actual = sha256Hex(data);
            if (!actual.equalsIgnoreCase(info.libSha256())) {
                throw new IllegalStateException("依赖库 SHA-256 校验失败：期望 " + info.libSha256() + "，实际 " + actual);
            }
        }
        Files.createDirectories(staging);
        int count = extractJars(data, staging, onlyJars);
        if (count == 0) {
            deleteRecursively(staging);
            if (onlyJars != null && !onlyJars.isEmpty()) {
                throw new IllegalStateException("依赖库升级包中未找到待更新的 jar：" + String.join(", ", onlyJars));
            }
            throw new IllegalStateException("依赖库升级包内容为空（未包含任何 jar）");
        }
        if (progress != null) {
            progress.accept(PROGRESS_STAGED_END); // 90%：依赖库已就绪，即将开始同步
        }
        logUpdate("依赖库升级包已解压 " + count + " 个 jar 到 " + staging
                + (onlyJars == null || onlyJars.isEmpty() ? "" : "（仅新增项）"));
        return staging;
    }

    /**
     * 将升级包中的 jar 解压到目标目录：仅接受根级 {@code *.jar}，忽略目录与其他文件，防止路径穿越。
     * 包级可见，便于 {@code UpdateServiceUpgradeTest} 直接验证。
     */
    static int extractJars(byte[] zipData, Path targetDir) throws java.io.IOException {
        return extractJars(zipData, targetDir, null);
    }

    /**
     * 将升级包中的 jar 解压到目标目录，可只解压指定名称的 jar。
     *
     * @param onlyNames 仅解压这些 jar；为 null 或空时解压全部
     */
    static int extractJars(byte[] zipData, Path targetDir, Set<String> onlyNames) throws java.io.IOException {
        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(zipData))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String name = Path.of(entry.getName()).getFileName().toString();
                if (!isSafeJarName(name)) {
                    continue;
                }
                if (onlyNames != null && !onlyNames.isEmpty() && !onlyNames.contains(name)) {
                    continue;
                }
                Files.copy(zip, targetDir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
                count++;
            }
        }
        return count;
    }

    /**
     * 将暂存目录中的 jar 就地同步到 lib：覆盖/新增远端 jar、删除远端已移除的 jar。
     */
    static boolean syncLibInPlace(Path libDir, Path staging) {
        return syncLibInPlace(libDir, staging, true);
    }
    
    /**
     * 将暂存目录中的 jar 就地同步到 lib。jar 被占用时会重试，仍失败返回 false（调用方转延迟同步）。
     *
     * @param pruneStale 是否删除 lib 中暂存目录之外的 jar；增量更新时为 false（仅新增，不删除已有 jar）
     */
    static boolean syncLibInPlace(Path libDir, Path staging, boolean pruneStale) {
        final int maxAttempts = 5;
        List<String> names;
        try (Stream<Path> stream = Files.list(staging)) {
            names = stream.map(path -> path.getFileName().toString()).filter(UpdateService::isSafeJarName).toList();
        } catch (java.io.IOException e) {
            logUpdate("读取依赖库暂存目录失败: " + e);
            return false;
        }
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                Files.createDirectories(libDir);
                for (String name : names) {
                    Path source = staging.resolve(name);
                    if (Files.isRegularFile(source)) {
                        Files.move(source, libDir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                if (pruneStale) {
                    try (Stream<Path> stream = Files.list(libDir)) {
                        List<Path> stale = stream.filter(path -> {
                            String name = path.getFileName().toString();
                            return isSafeJarName(name) && !names.contains(name);
                        }).toList();
                        for (Path path : stale) {
                            Files.deleteIfExists(path);
                        }
                    }
                }
                deleteRecursively(staging);
                logUpdate("依赖库同步完成，共 " + names.size() + " 个 jar"
                        + (pruneStale ? "" : "（仅新增项，未覆盖/删除已有 jar）"));
                return true;
            } catch (java.io.IOException e) {
                logUpdate("依赖库同步失败（第 " + attempt + "/" + maxAttempts + " 次）: " + e);
                try {
                    Thread.sleep(400);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    /** 递归删除目录（失败忽略，仅用于清理暂存数据） */
    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                try {
                    Files.deleteIfExists(path);
                } catch (java.io.IOException ignored) {
                    // 被占用则保留，下次启动再清理
                }
            }
        } catch (java.io.IOException ignored) {
            // 无删除权限时忽略
        }
    }

    /**
     * 将当前 exe 改名为 .old，带重试。共享冲突/安全软件锁定通常是瞬时的，短间隔多次尝试可绕过；
     * 其他 IO 错误（如磁盘满、权限）重试无意义，直接放弃转入延迟替换。
     */
    private static boolean renameExeToOldWithRetry(Path exe, Path oldFile) {
        final int maxAttempts = 5;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                Files.move(exe, oldFile, StandardCopyOption.REPLACE_EXISTING);
                if (attempt > 1) {
                    logUpdate("exe 改名 .old 于第 " + attempt + " 次重试成功");
                }
                return true;
            } catch (java.io.IOException e) {
                logUpdate("exe 改名 .old 失败（第 " + attempt + "/" + maxAttempts + " 次）: " + e);
            }
            try {
                Thread.sleep(400);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /**
     * 延迟替换兜底：exe / jar 被占用导致无法立即就位时，启动一个完全分离的 PowerShell 辅助进程，
     * 等待本进程退出（文件锁必然释放）后再完成可选的替换动作并拉起新 exe。
     * Windows 环境可用；辅助进程启动失败则抛出异常，由上层提示用户手动更新。
     */
    private static void scheduleDeferredSwap(Path dir, Path exe, Path newFile, Path oldFile, Path stagingLib, List<String> keepNames)
            throws java.io.IOException {
        scheduleDeferredSwap(dir, exe, newFile, oldFile, stagingLib, keepNames, true);
    }
    
    /**
     * 延迟替换兜底：等待本进程退出后完成替换并拉起新 exe。
     *
     * @param moveNames 暂存目录中要移动进 lib 的 jar 名
     * @param pruneLib  是否删除 lib 中不在 moveNames 的多余 jar（增量更新时为 false）
     */
    private static void scheduleDeferredSwap(Path dir, Path exe, Path newFile, Path oldFile, Path stagingLib, List<String> moveNames,
            boolean pruneLib) throws java.io.IOException {
        long pid = ProcessHandle.current().pid();
        Path targetExe = exe != null ? exe : dir.resolve(EXE_NAME);
        StringBuilder script = new StringBuilder("$ErrorActionPreference='Continue';")
                .append("Wait-Process -Id ").append(pid).append(" -ErrorAction SilentlyContinue;")
                .append("Start-Sleep -Milliseconds 300;");
        if (newFile != null) {
            script.append("$exe='").append(psQuote(targetExe)).append("';$new='").append(psQuote(newFile)).append("';$old='")
                    .append(psQuote(oldFile)).append("';")
                    .append("for($i=0;$i -lt 20;$i++){ try{ Move-Item -LiteralPath $exe -Destination $old -Force -ErrorAction Stop; break")
                    .append(" } catch { Start-Sleep -Milliseconds 500 } };")
                    .append("Move-Item -LiteralPath $new -Destination $exe -Force;");
        }
        if (stagingLib != null) {
            Path libDir = dir.resolve(LIB_DIR_NAME);
            script.append("$lib='").append(psQuote(libDir)).append("';$stage='").append(psQuote(stagingLib)).append("';")
                    .append("$move=@(").append(psQuotedList(moveNames)).append(");")
                    .append("New-Item -ItemType Directory -Path $lib -Force | Out-Null;")
                    .append("for($i=0;$i -lt 20;$i++){ try{")
                    .append(" foreach($n in $move){ $src=Join-Path $stage $n; if(Test-Path -LiteralPath $src){")
                    .append(" Move-Item -LiteralPath $src -Destination (Join-Path $lib $n) -Force -ErrorAction Stop } };");
            if (pruneLib) {
                script.append(" Get-ChildItem -LiteralPath $lib -Filter *.jar -File | Where-Object { $move -notcontains $_.Name }")
                        .append(" | ForEach-Object { Remove-Item -LiteralPath $_.FullName -Force -ErrorAction Stop };");
            }
            script.append(" break")
                    .append(" } catch { Start-Sleep -Milliseconds 500 } };")
                    .append("Remove-Item -LiteralPath $stage -Recurse -Force -ErrorAction SilentlyContinue;");
        }
        script.append("Start-Process -FilePath '").append(psQuote(targetExe)).append("' -WorkingDirectory '").append(psQuote(dir)).append("'");
        Process helper = new ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", script.toString())
                .directory(dir.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        logUpdate("延迟替换辅助进程已启动 pid=" + helper.pid() + "，等待本进程(" + pid + ")退出后执行替换");
    }

    /** PowerShell 数组字面量：'a.jar','b.jar' */
    private static String psQuotedList(List<String> names) {
        if (names == null || names.isEmpty()) {
            return "";
        }
        return names.stream().map(name -> "'" + name.replace("'", "''") + "'").collect(java.util.stream.Collectors.joining(","));
    }

    /** PowerShell 单引号字符串字面量转义：' → '' */
    private static String psQuote(Path path) {
        return path.toString().replace("'", "''");
    }
    
    /**
     * 重启失败异常：exe 已替换成功，仅自动拉起新进程失败，用户手动启动即可。
     */
    public static class RestartException extends IllegalStateException {
        
        public RestartException(String message) {
            super(message);
        }
    }
    
    /**
     * 启动新版 exe，成功返回 true。 依次尝试两种方式： 1. 直接启动（输出重定向到 DISCARD，避免旧进程退出后管道断裂导致新进程阻塞/退出） 2. 通过 cmd start 完全脱离父子进程关系启动（兼容部分安全软件/权限拦截场景）
     */
    private static boolean restartApplication(Path dir) {
        // 方式一：直接启动
        try {
            new ProcessBuilder(dir.resolve(EXE_NAME).toString()).directory(dir.toFile()).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            logUpdate("重启方式一（直接启动）成功");
            return true;
        } catch (Exception e) {
            logUpdate("重启方式一失败: " + e);
        }
        // 方式二：cmd start 分离启动（支持路径含空格）
        try {
            new ProcessBuilder("cmd", "/c", "start", "", "/D", dir.toString(), EXE_NAME).directory(dir.toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            logUpdate("重启方式二（cmd start）成功");
            return true;
        } catch (Exception e) {
            logUpdate("重启方式二失败: " + e);
        }
        return false;
    }
    
    /**
     * 追加更新日志到 {应用目录}/logs/update.log，便于排查更新/重启问题（失败不影响主流程）。
     */
    private static void logUpdate(String message) {
        try {
            Path exe = new UpdateService().currentExePath();
            Path baseDir = exe != null ? exe.getParent() : Path.of(System.getProperty("user.dir"));
            Path logFile = baseDir.resolve("logs").resolve("update.log");
            Files.createDirectories(logFile.getParent());
            Files.writeString(logFile, java.time.LocalDateTime.now() + " " + message + System.lineSeparator(),
                    java.nio.charset.StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // 日志失败不影响更新流程
        }
    }
    
    /**
     * 清理上次升级遗留的 .old / .new / lib.new 文件（应用启动时调用）。
     */
    public static void cleanupObsoleteFiles() {
        try {
            Path exe = new UpdateService().currentExePath();
            if (exe == null) {
                return;
            }
            Files.deleteIfExists(exe.getParent().resolve(EXE_NAME + ".old"));
            Files.deleteIfExists(exe.getParent().resolve(EXE_NAME + ".new"));
            deleteRecursively(exe.getParent().resolve(LIB_DIR_NAME + LIB_STAGING_SUFFIX));
        } catch (Exception ignored) {
            // 清理失败不影响启动
        }
    }
    
    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
    
    private static String sha256Hex(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) {
                digest.update(buffer, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
