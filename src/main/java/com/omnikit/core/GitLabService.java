package com.omnikit.core;

import com.omnikit.model.CommitParams;
import com.omnikit.model.FileParams;
import com.omnikit.model.GitLabAuthConfig;
import com.omnikit.util.GlobalUtil;
import com.omnikit.util.SQLiteConfigUtil;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.mysql.cj.util.StringUtils;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.gitlab4j.api.GitLabApi;
import org.gitlab4j.api.GitLabApiException;
import org.gitlab4j.api.models.Branch;
import org.gitlab4j.api.models.Commit;
import org.gitlab4j.api.models.CommitAction;
import org.gitlab4j.api.models.CommitPayload;
import org.gitlab4j.api.models.Project;
import org.gitlab4j.api.models.RepositoryFile;
import org.gitlab4j.api.models.RepositoryFileResponse;
import org.gitlab4j.models.Constants;

/**
 * GitLab 接口服务
 *
 * @author liuweiping
 * @date 2026-07-07
 **/
@Slf4j
public class GitLabService {
    
    /** 登录后的客户端引用：可能被后台自动登录线程写入，需保证可见性 */
    private volatile GitLabApi gitLabClient;
    
    /** 自动登录是否进行中：窗口反复激活时防止并发重复登录 */
    private final AtomicBoolean autoLoginInFlight = new AtomicBoolean(false);
    
    /** 当前进行中的登录计数（自动登录与手动登录共用）：界面据此等待登录结束后再刷新 */
    private final AtomicInteger loginInProgress = new AtomicInteger();
    
    /** 会话代次：logout 时递增，用于丢弃登出后返回的过期登录结果 */
    private final AtomicLong authGeneration = new AtomicLong();
    
    /** 上次自动登录尝试时间：失败后按间隔节流重试 */
    private volatile long lastAutoLoginAttemptAt;
    
    /** 自动登录失败后的重试间隔（毫秒） */
    private static final long AUTO_LOGIN_RETRY_INTERVAL_MS = 30_000L;
    
    @Getter
    private volatile GitLabAuthConfig gitLabAuthConfig;
    
    private final Cache<Long, List<Project>> PROJECT_CACHE = CacheBuilder.newBuilder().maximumSize(1000).expireAfterWrite(Duration.ofHours(2))
            .build();
    
    private final Cache<String, List<Branch>> BRANCH_CACHE = CacheBuilder.newBuilder().maximumSize(1000).expireAfterWrite(Duration.ofMinutes(2))
            .build();
    
    // ────────── 单例 ──────────
    private static final GitLabService INSTANCE = new GitLabService();
    
    public static GitLabService getInstance() {
        return INSTANCE;
    }
    
    private GitLabService() {
    }
    
    /**
     * gitlab 登录
     *
     * @param login       gitlab 登录信息
     * @param isAutoLogin 是否自动登录
     * @return token
     */
    public synchronized GitLabApi login(GitLabAuthConfig login, boolean isAutoLogin) {
        long generation = authGeneration.get();
        loginInProgress.incrementAndGet();
        try {
            final GitLabApi gitLabApi = GitLabApi.oauth2Login(login.getUrl(), login.getUsername(), login.getPassword());
            if (authGeneration.get() == generation) {
                this.gitLabClient = gitLabApi;
                log.info("[GitLab] Login success, url: {}, revision: {}", login.getUrl(), gitLabApi.getVersion().toString());
            } else {
                log.info("[GitLab] 登录完成但会话已登出，丢弃本次登录结果");
            }
            return gitLabApi;
        } catch (Exception ex) {
            if (isAutoLogin) {
                log.warn("[GitLab] Login failed, try to auto login");
                return null;
            }
            log.error("[GitLab] Login failed", ex);
            throw new RuntimeException("[GitLab] Login Failed!" + ex.getMessage(), ex);
        } finally {
            loginInProgress.decrementAndGet();
        }
    }
    
    public void autoLogin() {
        gitLabClient(true);
    }
    
    /**
     * 异步自动登录：窗口激活等 UI 回调中调用，登录请求放到后台线程执行，
     * 避免同步网络请求阻塞 EDT 导致整个界面（含所有输入框）间歇性无响应
     */
    public void autoLoginAsync() {
        if (this.gitLabClient != null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastAutoLoginAttemptAt < AUTO_LOGIN_RETRY_INTERVAL_MS) {
            return;
        }
        if (!autoLoginInFlight.compareAndSet(false, true)) {
            return;
        }
        lastAutoLoginAttemptAt = now;
        Thread worker = new Thread(() -> {
            try {
                gitLabClient(true);
            } catch (Exception ex) {
                log.debug("[GitLab] Auto login skipped: {}", ex.getMessage());
            } finally {
                autoLoginInFlight.set(false);
            }
        }, "gitlab-auto-login");
        worker.setDaemon(true);
        worker.start();
    }
    
    /**
     * 登录是否仍在进行（含自动登录与手动登录）：界面据此区分“正在登录”与“确实未登录”
     */
    public boolean isLoginInProgress() {
        return autoLoginInFlight.get() || loginInProgress.get() > 0;
    }
    
    /**
     * 登出：不加锁，避免后台登录正在持有锁进行 HTTP 请求时把 EDT（应用退出路径）阻塞
     */
    public void logout() {
        authGeneration.incrementAndGet();
        PROJECT_CACHE.cleanUp();
        BRANCH_CACHE.cleanUp();
        gitLabClient = null;
        lastAutoLoginAttemptAt = 0;
    }
    
    /**
     * 获取项目列表
     *
     * @return 项目列表
     */
    public List<Project> getProjectList() {
        try {
            if (gitLabAuthConfig != null) {
                final List<Project> projects = PROJECT_CACHE.getIfPresent(gitLabAuthConfig.getId());
                if (projects != null && !projects.isEmpty()) {
                    return projects;
                }
            }
            final List<Project> projects = gitLabClient(false).getProjectApi().getProjects();
            if (projects != null && !projects.isEmpty()) {
                if (gitLabAuthConfig != null) {
                    PROJECT_CACHE.put(gitLabAuthConfig.getId(), projects);
                }
            }
            return projects;
        } catch (Exception ex) {
            throw new RuntimeException("[GitLab] Get Project Failed!" + ex.getMessage(), ex);
        }
    }
    
    /**
     * 获取项目分支列表
     *
     * @param projectOrId 项目id
     * @return 分支列表
     */
    public List<Branch> getBranchList(String projectOrId) {
        try {
            List<Branch> branches = BRANCH_CACHE.getIfPresent(projectOrId);
            if (branches != null && !branches.isEmpty()) {
                return branches;
            }
            branches = gitLabClient(false).getRepositoryApi().getBranches(projectOrId);
            if (branches != null && !branches.isEmpty()) {
                BRANCH_CACHE.put(projectOrId, branches);
            }
            return gitLabClient(false).getRepositoryApi().getBranches(projectOrId);
        } catch (Exception ex) {
            throw new RuntimeException("[GitLab] Get Project Branch Failed!" + ex.getMessage(), ex);
        }
    }
    
    /**
     * 创建文件
     *
     * @param projectOrId   项目ID或路径
     * @param file          文件信息
     * @param branch        分支
     * @param commitMessage 内容
     * @return 结果
     */
    public RepositoryFileResponse createFile(String projectOrId, RepositoryFile file, String branch, String commitMessage) {
        try {
            return gitLabClient(false).getRepositoryFileApi().createFile(projectOrId, file, branch, commitMessage);
        } catch (Exception ex) {
            throw new RuntimeException("[GitLab] Create File Failed!" + ex.getMessage(), ex);
        }
    }
    
    /**
     * 更新文件
     *
     * @param projectOrId   项目ID或路径
     * @param file          文件信息
     * @param branch        分支
     * @param commitMessage 内容
     * @return 结果
     */
    public RepositoryFileResponse updateFile(String projectOrId, RepositoryFile file, String branch, String commitMessage) {
        try {
            return gitLabClient(false).getRepositoryFileApi().updateFile(projectOrId, file, branch, commitMessage);
        } catch (Exception ex) {
            throw new RuntimeException("[GitLab] Update File Failed!" + ex.getMessage(), ex);
        }
    }
    
    /**
     * 新增或跟新文件
     *
     * @param fileParams 文件参数
     * @return 响应参数
     */
    public RepositoryFileResponse createOrUpdateFile(FileParams fileParams) {
        fileParams.setFilePath(GlobalUtil.getFullFilePath(fileParams.getFilePath(), fileParams.getFileName()));
        //判断文件是否存在
        final RepositoryFile fileRes = existsGetFile(fileParams.getProjectOrId(), fileParams.getFilePath(), fileParams.getBranch());
        final RepositoryFile file = new RepositoryFile();
        file.setEncoding(Constants.Encoding.forValue(fileParams.getEncoding()));
        file.setContent(fileParams.getContent());
        if (fileRes == null || StringUtils.isNullOrEmpty(fileRes.getFilePath())) {
            file.setFileName(fileParams.getFileName());
            file.setFilePath(fileParams.getFilePath());
            fileParams.setCommitMessage("feat: 新增文件" + (fileParams.getCommitMessage() != null ? fileParams.getCommitMessage() : ""));
            return createFile(fileParams.getProjectOrId(), file, fileParams.getBranch(), fileParams.getCommitMessage());
        }
        file.setFileName(fileRes.getFileName());
        file.setFilePath(fileRes.getFilePath());
        file.setLastCommitId(fileRes.getLastCommitId());
        fileParams.setCommitMessage("feat: 更新文件" + (fileParams.getCommitMessage() != null ? fileParams.getCommitMessage() : ""));
        return updateFile(fileParams.getProjectOrId(), file, fileParams.getBranch(), fileParams.getCommitMessage());
    }
    
    /**
     * 获取文件内容
     *
     * @param projectOrId 项目ID或路径
     * @param filePath    文件路径
     * @param branch      The name of branch, tag or commit
     * @return 文件内容
     */
    public RepositoryFile getFile(String projectOrId, String filePath, String branch) {
        try {
            return gitLabClient(false).getRepositoryFileApi().getFile(projectOrId, filePath, branch);
        } catch (Exception ex) {
            throw new RuntimeException("[GitLab] Get File Failed! " + ex.getMessage(), ex);
        }
    }
    
    public RepositoryFile existsGetFile(String projectOrId, String filePath, String branch) {
        try {
            return gitLabClient(false).getRepositoryFileApi().getFile(projectOrId, filePath, branch);
        } catch (Exception ex) {
            if (ex instanceof GitLabApiException gitLabApiException) {
                if (gitLabApiException.getHttpStatus() == 404) {
                    return null;
                }
            }
            throw new RuntimeException("[GitLab] Get File Failed! " + ex.getMessage(), ex);
        }
    }
    
    /**
     * 获取文件流
     *
     * @param projectOrId 项目ID或路径
     * @param filePath    文件路径
     * @param branch      The name of branch, tag or commit
     * @return 文件流
     */
    public InputStream getRawFile(String projectOrId, String filePath, String branch) {
        try {
            return gitLabClient(false).getRepositoryFileApi().getRawFile(projectOrId, filePath, branch);
        } catch (Exception ex) {
            throw new RuntimeException("[GitLab] Get File Stream Failed!" + ex.getMessage(), ex);
        }
    }
    
    public boolean isLogin() {
        return gitLabClient != null;
    }
    
    /**
     * 提交代码
     *
     * @param commitParams 提交参数
     * @return 提交结果
     */
    public Commit commit(CommitParams commitParams) {
        try {
            CommitPayload commitPayload = new CommitPayload();
            commitPayload.setBranch(commitParams.getBranch());
            commitPayload.setCommitMessage(commitParams.getCommitMessage());
            final CommitAction commitAction = new CommitAction();
            commitAction.setAction(CommitAction.Action.forValue(commitParams.getAction()));
            commitAction.setContent(commitParams.getContent());
            commitAction.setFilePath(commitParams.getFilePath());
            commitAction.setEncoding(Constants.Encoding.forValue(commitParams.getEncoding()));
            commitPayload.setActions(List.of(commitAction));
            return gitLabClient(false).getCommitsApi().createCommit(commitParams.getProjectOrId(), commitPayload);
        } catch (Exception ex) {
            throw new RuntimeException("[GitLab] Commit Failed!" + ex.getMessage(), ex);
        }
    }
    
    
    private synchronized GitLabApi gitLabClient(boolean isAutoLogin) {
        if (this.gitLabClient == null) {
            final GitLabAuthConfig gitLabAuthConfig = SQLiteConfigUtil.getInstance().loadGitLabAuthConfig();
            this.gitLabAuthConfig = gitLabAuthConfig;
            if (gitLabAuthConfig == null) {
                throw new RuntimeException("[GitLab] 未配置 GitLab");
            }
            this.login(gitLabAuthConfig, isAutoLogin);
        }
        return this.gitLabClient;
    }
    
    
}
