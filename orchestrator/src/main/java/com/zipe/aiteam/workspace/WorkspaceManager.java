package com.zipe.aiteam.workspace;

import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.task.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 每個任務的隔離工作區。
 *
 * <h2>為什麼是獨立 clone 而不是 git worktree</h2>
 *
 * 原設計寫的是 worktree，實測後改掉。
 * worktree 的 .git 只是一個指向主 repo .git/worktrees 的指標檔，
 * index 與新物件都寫在主 repo 底下。沙箱只開放工作區可寫時，
 * git add 會直接失敗：index.lock: Read-only file system。
 *
 * 要讓 worktree 能動，就得把主 repo 的 .git 也開放可寫 ——
 * 那等於讓 agent 有能力改寫 master 的 ref、刪分支、弄壞整個 repo。
 * 換成獨立 clone 後，工作區完全自給自足，主 repo 連 .git 都是唯讀的。
 *
 * 代價是每個任務約 9 MB、0.3 秒，對 7 MB 的 repo 完全可以接受。
 *
 * <h2>這個類別不在沙箱裡執行</h2>
 *
 * 它是 orchestrator 自己的準備工作，需要主 repo 之外的寫入能力（clone、fetch）。
 * agent 拿到的是準備好的結果，不是準備的過程。
 */
@Component
public class WorkspaceManager {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceManager.class);

    /** 目錄前綴。listTaskIds() 靠它辨認工作區，也是刪除防護的一部分。 */
    private static final String DIR_PREFIX = "task-";

    /**
     * 基準分支記在工作區的 local git config，供之後開 PR 時決定 merge 目標。
     * 存在工作區而不是記憶體，是為了讓服務重啟後仍然知道 PR 要合併到哪。
     */
    public static final String BASE_BRANCH_CONFIG_KEY = "ai-team.base-branch";

    /**
     * 基準的 commit SHA。
     *
     * 分支名稱不夠用：工作區是從主 repo clone 出來的，只會有 master 與
     * origin/master，**沒有 develop 這個 ref** —— `git log develop..HEAD` 會直接失敗。
     * 開 PR 需要分支名稱（GitHub 要），算「多了哪些 commit」需要 SHA，兩個都要存。
     */
    public static final String BASE_SHA_CONFIG_KEY = "ai-team.base-sha";

    private final AiTeamProperties props;

    public WorkspaceManager(AiTeamProperties props) {
        this.props = props;
    }

    // ------------------------------------------------------------------ 位置

    public Path pathFor(String taskId) {
        return props.workspacesPath().resolve(DIR_PREFIX + taskId);
    }

    public String branchFor(String taskId) {
        return props.branchPrefix() + taskId;
    }

    // ------------------------------------------------------------------ 建立

    /**
     * 為任務準備一個乾淨的工作區，回傳其路徑。
     *
     * 重新開始時先封存原工作區（含未提交修改）再 clone。
     * 額度續跑不呼叫 provision，必須沿用原現場。
     *
     * 分支基準取自主 repo 的 refs/remotes/origin 之下的預設分支，
     * 不是本機分支 —— 本機分支可能落後。取基準前會先 fetch，
     * fetch 失敗只警告不中斷（可能只是暫時離線），此時以稍舊的基準繼續。
     */
    public Path provision(Task task) throws WorkspaceException {
        return provision(task, props.repoPath(), null);
    }

    public Path provision(Task task, Path repository, String configuredBase) throws WorkspaceException {
        if (!task.id().matches("[0-9]+")) throw new WorkspaceException("無效的任務 ID，拒絕移動工作區");
        Path repo = repository;
        Path ws = pathFor(task.id());

        if (Files.exists(ws)) {
            try {
                Path archive = props.workspacesPath().toAbsolutePath().resolveSibling("workspace-archives");
                Files.createDirectories(archive);
                Files.move(ws, archive.resolve("task-" + task.id() + "-" + java.util.UUID.randomUUID()));
            } catch (java.io.IOException e) {
                throw new WorkspaceException("無法封存原工作區，拒絕重新開始", e);
            }
        }

        try {
            Files.createDirectories(props.workspacesPath());
        } catch (IOException e) {
            throw new WorkspaceException("無法建立工作區根目錄：" + props.workspacesPath(), e);
        }

        // 只 fetch，不碰主 repo 的本機分支與工作樹 —— 主 repo 對這個系統而言是唯讀的基準。
        try {
            fetchMain(repo, "fetch", "--quiet", "origin");
        } catch (WorkspaceException e) {
            log.warn("fetch 主 repo 失敗，將以本機既有的 origin 基準建立工作區：{}", e.getMessage());
        }

        String base = configuredBase == null ? detectBaseBranch(repo) : configuredBase;

        git(props.workspacesPath(), "clone", "--no-hardlinks", "--quiet",
                repo.toString(), ws.toString());

        // 從主 repo 取最新的 origin 基準分支，確保起點不是 clone 當下的本機分支。
        git(ws, "fetch", "--quiet", repo.toString(), "refs/remotes/origin/" + base);
        git(ws, "checkout", "--quiet", "-b", branchFor(task.id()), "FETCH_HEAD");

        // clone 出來的 origin 指向本機路徑，改回真正的遠端，之後推分支才有意義。
        String originUrl = gitOutput(repo, "remote", "get-url", "origin");
        git(ws, "remote", "set-url", "origin", originUrl);

        // 寫在工作區的 local config：不需要也不應該改動使用者的 ~/.gitconfig。
        git(ws, "config", "user.name", props.gitUserName());
        git(ws, "config", "user.email", props.gitUserEmail());
        git(ws, "config", BASE_BRANCH_CONFIG_KEY, base);
        git(ws, "config", BASE_SHA_CONFIG_KEY, gitOutput(ws, "rev-parse", "HEAD"));

        String head = gitOutput(ws, "rev-parse", "--short", "HEAD");
        log.info("任務 {} 的工作區已就緒：{}（分支 {}，基準 {} @ {}）",
                task.id(), ws, branchFor(task.id()), base, head);
        return ws;
    }

    // ------------------------------------------------------------------ 清除

    /**
     * 刪除某任務的工作區。不存在時安靜返回。
     *
     * 這是這個類別唯一的破壞性操作，刪除前要通過兩道防護：
     * 路徑必須真的位於 workspaces 之下，且目錄名必須是 task- 開頭。
     * 少了它們，一個設錯的 AI_TEAM_WORKSPACES 就足以刪掉不該刪的東西。
     */
    /**
     * 承接任務的工作區：照一般流程從基準分支建立，再把原任務分支的 HEAD 帶進來接著做。
     *
     * 原任務的提交通常只存在它的本機工作區（還沒推送），所以不能只靠主 repo；
     * 若只用 provision，新任務會從基準分支重新開始，完全看不到原任務的成果。
     * 基準 commit 改為原任務分支與基準分支的分岔點，之後 PR 與「自基準以來的提交」才會包含原任務的成果。
     */
    public Path provisionFrom(Task task, Path repository, String configuredBase,
                              String parentId, String parentBranch, String parentHead) throws WorkspaceException {
        if (parentId == null || !parentId.matches("[0-9]+")) throw new WorkspaceException("無效的原任務 ID，拒絕承接");
        if (parentBranch == null || parentBranch.isBlank() || parentHead == null || parentHead.isBlank())
            throw new WorkspaceException("缺少原任務的分支或 commit，拒絕承接");
        Path parent = pathFor(parentId);
        if (!Files.isDirectory(parent.resolve(".git"))) throw new WorkspaceException("原任務工作區不存在，無法承接：" + parent);

        Path ws = provision(task, repository, configuredBase);
        git(ws, "fetch", "--quiet", parent.toString(), "refs/heads/" + parentBranch);
        String fetched = gitOutput(ws, "rev-parse", "FETCH_HEAD");
        if (!fetched.equals(parentHead))
            throw new WorkspaceException("原任務分支的最新 commit 已變動，拒絕承接：預期 " + parentHead + "，實際 " + fetched);
        git(ws, "reset", "--hard", "--quiet", parentHead);

        String base = gitOutput(ws, "config", "--get", BASE_BRANCH_CONFIG_KEY);
        git(ws, "fetch", "--quiet", repository.toString(), "refs/remotes/origin/" + base);
        git(ws, "config", BASE_SHA_CONFIG_KEY, gitOutput(ws, "merge-base", parentHead, "FETCH_HEAD"));
        git(ws, "config", "ai-team.continuation-of", parentId);
        log.info("任務 {} 承接任務 {}：工作區從 {} 的 {} 開始", task.id(), parentId, parentBranch, parentHead);
        return ws;
    }

    /**
     * 承接任務建立後立刻併入最新基準，讓唯讀的前段節點（intake、設計、計畫）也看得到基準的新程式。
     * 沒有衝突時由系統提交合併 commit；有衝突時放棄合併、還原基準記錄並維持原任務 commit，
     * 留給實作節點動手前的 BaseSync 交由角色解（唯讀節點解不了衝突）。
     */
    public BaseMerge syncSuccessorBase(String taskId, Path repository, String parentHead) throws WorkspaceException {
        String previousBase = baseSha(taskId);
        try {
            BaseMerge merge = mergeBase(taskId, repository, baseBranch(taskId), parentHead);
            if (!merge.conflicts().isEmpty()) restoreParent(taskId, previousBase, parentHead);
            return merge;
        } catch (WorkspaceException e) {
            restoreParent(taskId, previousBase, parentHead);
            throw e;
        }
    }

    private void restoreParent(String taskId, String previousBase, String parentHead) throws WorkspaceException {
        Path ws = pathFor(taskId);
        abortMerge(taskId);
        git(ws, "reset", "--hard", "--quiet", parentHead);
        git(ws, "config", BASE_SHA_CONFIG_KEY, previousBase);
    }

    public void discard(String taskId) throws WorkspaceException {
        Path ws = pathFor(taskId).toAbsolutePath().normalize();
        Path root = props.workspacesPath().toAbsolutePath().normalize();

        if (!ws.startsWith(root) || ws.equals(root)) {
            throw new WorkspaceException("拒絕刪除：" + ws + " 不在工作區根目錄 " + root + " 之下");
        }
        if (!ws.getFileName().toString().startsWith(DIR_PREFIX)) {
            throw new WorkspaceException("拒絕刪除：" + ws + " 不像工作區目錄（應為 "
                    + DIR_PREFIX + " 開頭）");
        }
        if (!Files.exists(ws)) return;

        try {
            deleteRecursively(ws);
            log.info("已刪除工作區 {}", ws);
        } catch (IOException e) {
            throw new WorkspaceException("刪除工作區失敗：" + ws, e);
        }
    }

    /**
     * 只刪工作區裡可重建的建置產物（node_modules、build、.next、.gradle…），git 工作樹、.git、未提交修改都保留，
     * HEAD 與 git status 不變。回傳刪掉的相對目錄。
     *
     * 判斷只用 repo 內的 .gitignore（{@code --exclude-per-directory}），不讀 .git/info/exclude 與使用者全域 excludesFile：
     * info/exclude 是系統寫操作輸出目錄（服務部署請求與收據）的地方，那些目錄另外列為保護；只刪整個被忽略的目錄，
     * 不碰零散的被忽略檔（多半是本機設定）；頂層隱藏目錄（.claude、.codex、.venv…）一律跳過。
     * .gitignore 本身有未提交修改時不動：那代表忽略規則可能被改過，不能據以刪除。
     * 2026-11-05 實測：PR_CREATED 工作區 1.9G 中約 1.8G 是這類產物，.git 只有 59M。
     */
    public List<String> removeBuildOutputs(String taskId) throws WorkspaceException {
        if (!taskId.matches("[0-9]+")) throw new WorkspaceException("無效的任務 ID，拒絕清理工作區");
        Path ws = pathFor(taskId).toAbsolutePath().normalize();
        if (!Files.isDirectory(ws.resolve(".git"), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return List.of();
        for (String entry : gitOutput(ws, "status", "--porcelain", "-z", "--untracked-files=all").split("\0"))
            if (entry.length() > 3 && (entry.substring(3).equals(".gitignore") || entry.substring(3).endsWith("/.gitignore"))) {
                log.info("工作區 task-{} 的 .gitignore 有未提交修改，不清理建置產物", taskId);
                return List.of();
            }
        List<String> protectedDirs = managedExcludes(ws);
        List<String> removed = new ArrayList<>();
        for (String entry : gitOutput(ws, "ls-files", "-z", "--others", "--ignored", "--directory",
                "--exclude-per-directory=.gitignore").split("\0")) {
            if (!entry.endsWith("/")) continue;
            String dir = entry.substring(0, entry.length() - 1);
            if (dir.isEmpty() || dir.startsWith(".") || java.util.Arrays.stream(dir.split("/")).anyMatch(s -> s.isEmpty() || s.equals("..") || s.equals(".git")))
                continue;
            if (protectedDirs.stream().anyMatch(p -> dir.equals(p) || dir.startsWith(p + "/") || p.startsWith(dir + "/"))) continue;
            Path target = ws.resolve(dir).normalize();
            if (!target.startsWith(ws) || target.equals(ws) || Files.isSymbolicLink(target)
                    || !Files.isDirectory(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
            try {
                deleteTreeNoFollow(target);
                removed.add(dir);
            } catch (IOException | java.io.UncheckedIOException e) {
                log.warn("刪除工作區 task-{} 的建置產物 {} 失敗：{}", taskId, dir, e.toString());
            }
        }
        if (!removed.isEmpty()) log.info("已刪除工作區 task-{} 的建置產物：{}", taskId, removed);
        return List.copyOf(removed);
    }

    /** .git/info/exclude 中系統管理區塊列的操作輸出目錄（相對路徑，不含前後斜線）。 */
    private static List<String> managedExcludes(Path ws) {
        Path file = ws.resolve(".git/info/exclude");
        if (!Files.isRegularFile(file)) return List.of();
        List<String> dirs = new ArrayList<>();
        boolean inside = false;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.equals(EXCLUDE_BEGIN)) inside = true;
                else if (line.equals(EXCLUDE_END)) inside = false;
                else if (inside && !line.isBlank()) dirs.add(line.replaceAll("^/+|/+$", ""));
            }
        } catch (IOException e) {
            log.warn("讀取 {} 失敗：{}", file, e.toString());
        }
        return dirs;
    }

    /** 不跟隨 symlink：node_modules 常有指到外部的連結，對連結 setWritable 會改到目標。 */
    private static void deleteTreeNoFollow(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                if (!Files.isSymbolicLink(p)) p.toFile().setWritable(true);
                Files.deleteIfExists(p);
            }
        }
    }

    // ------------------------------------------------------------------ 唯讀副本

    private static final String READ_PREFIX = "read-";
    private static final String READ_READY = "ai-team-read-copy";

    /** 任務並行時，帶附件的唯讀工作使用的專用副本位置；與可寫工作區分開命名，不會被當成任務工作區。 */
    public Path readCopyPath(String taskId) { return props.workspacesPath().resolve(READ_PREFIX + taskId); }

    /** 取得唯讀副本，沒有就以主 repo 記錄的 origin/基準 建立。物件與主 repo 用硬連結共用，只多佔工作樹的空間。 */
    public Path readCopy(String taskId, Path repository, String base) throws WorkspaceException {
        Path copy = readCopyPath(taskId);
        if (Files.isRegularFile(copy.resolve(".git").resolve(READ_READY))) return copy;
        if (!taskId.matches("[0-9]+")) throw new WorkspaceException("無效的任務 ID，拒絕建立唯讀副本");
        synchronized (repository.toAbsolutePath().normalize().toString().intern()) {
            discardReadCopy(taskId);
            try {
                Files.createDirectories(props.workspacesPath());
                // 遠端先取別的名字，避免主 repo 的本機分支被誤當成 origin/* 記錄。
                git(props.workspacesPath(), "clone", "--quiet", "--local", "--no-checkout", "--origin", "main-copy",
                        repository.toAbsolutePath().toString(), copy.toAbsolutePath().toString());
                git(copy, "remote", "remove", "main-copy");
                git(copy, "remote", "add", "origin", gitOutput(repository, "remote", "get-url", "origin"));
                syncReadCopy(taskId, repository, base);
                Files.createFile(copy.resolve(".git").resolve(READ_READY));
                return copy;
            } catch (IOException e) {
                throw new WorkspaceException("無法建立任務的唯讀副本", e);
            }
        }
    }

    /** 把唯讀副本更新到主 repo 目前記錄的 origin/基準，回傳其 commit。只在該任務沒有 agent 執行時呼叫。 */
    public String syncReadCopy(String taskId, Path repository, String base) throws WorkspaceException {
        Path copy = readCopyPath(taskId);
        synchronized (repository.toAbsolutePath().normalize().toString().intern()) {
            git(copy, "fetch", "--quiet", "--prune", repository.toAbsolutePath().toString(), "+refs/remotes/origin/*:refs/remotes/origin/*");
            git(copy, "checkout", "--quiet", "--force", "--no-track", "-B", base, "refs/remotes/origin/" + base);
            return gitOutput(copy, "rev-parse", "HEAD");
        }
    }

    /** 這一輪結束後移除副本；下一輪需要時重建。失敗只記 log，啟動時會再清一次。 */
    public void discardReadCopy(String taskId) {
        if (taskId == null || !taskId.matches("[0-9]+") || props.workspacesPath() == null) return;
        Path copy = readCopyPath(taskId);
        if (!Files.exists(copy, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        try { deleteRecursively(copy); }
        catch (IOException e) { log.warn("刪除任務 {} 的唯讀副本失敗：{}", taskId, e.toString()); }
    }

    /** 服務啟動時清除上次中斷留下的唯讀副本。 */
    public void discardReadCopies() {
        Path root = props.workspacesPath();
        if (root == null || !Files.isDirectory(root)) return;
        try (Stream<Path> s = Files.list(root)) {
            s.map(p -> p.getFileName().toString()).filter(n -> n.matches(READ_PREFIX + "[0-9]+")).toList()
                    .forEach(n -> discardReadCopy(n.substring(READ_PREFIX.length())));
        } catch (IOException e) { log.warn("清除殘留的唯讀副本失敗：{}", e.toString()); }
    }

    /** 目前磁碟上存在的工作區對應的任務編號。啟動清理用。 */
    public List<String> listTaskIds() {
        Path root = props.workspacesPath();
        if (!Files.isDirectory(root)) return List.of();
        try (Stream<Path> s = Files.list(root)) {
            return s.filter(Files::isDirectory)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.startsWith(DIR_PREFIX))
                    .map(n -> n.substring(DIR_PREFIX.length()))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            log.warn("列出工作區失敗：{}", e.toString());
            return List.of();
        }
    }

    // ------------------------------------------------------------------ git

    /**
     * 決定開分支的基準。
     *
     * 順序：明確設定 > develop > origin 的預設分支 > 主 repo 目前的分支。
     *
     * develop 優先的理由：走 gitflow 的專案，變更不該以 master 為基準。
     * 這類專案規定「feature → develop → master，不可直接進 master」——
     * 從 master 開分支會做出一個永遠合不進去的 PR。
     * 這是慣例而非通則，所以可用 AI_TEAM_BASE_BRANCH 覆寫，並且一定記錄選了什麼。
     */
    private String detectBaseBranch(Path repo) throws WorkspaceException {
        String configured = props.baseBranch();
        if (!configured.isEmpty()) {
            log.info("開分支基準：{}（來自 AI_TEAM_BASE_BRANCH）", configured);
            return configured;
        }
        if (remoteBranchExists(repo, "develop")) {
            log.info("開分支基準：develop（遠端有 develop，視為 gitflow 專案）");
            return "develop";
        }
        try {
            String ref = gitOutput(repo, "symbolic-ref", "--short", "refs/remotes/origin/HEAD");
            String base = ref.startsWith("origin/") ? ref.substring("origin/".length()) : ref;
            log.info("開分支基準：{}（origin 的預設分支）", base);
            return base;
        } catch (WorkspaceException e) {
            String fallback = gitOutput(repo, "rev-parse", "--abbrev-ref", "HEAD");
            log.warn("讀不到 origin 的 HEAD，改用主 repo 目前的分支 {} 當基準", fallback);
            return fallback;
        }
    }

    /** 基準分支名稱與它在 origin 上的最新 commit。 */
    public record BaseRef(String branch, String sha) {}

    /**
     * 取基準分支的最新 commit，供基準驗證使用；與開工作區相同：先 fetch（失敗只警告），讀 refs/remotes/origin。
     * 不建立工作區、不碰主 repo 的本機分支與工作樹。
     */
    public BaseRef baseRef(Path repository, String configuredBase) throws WorkspaceException {
        try {
            fetchMain(repository, "fetch", "--quiet", "origin");
        } catch (WorkspaceException e) {
            log.warn("fetch 主 repo 失敗，基準驗證改用本機既有的 origin 基準：{}", e.getMessage());
        }
        String base = configuredBase == null || configuredBase.isBlank() ? detectBaseBranch(repository) : configuredBase;
        String sha = gitOutput(repository, "rev-parse", "--verify", "refs/remotes/origin/" + base + "^{commit}");
        if (!sha.matches("[0-9a-f]{40,64}")) throw new WorkspaceException("無法取得基準分支 " + base + " 的 commit");
        return new BaseRef(base, sha);
    }

    /**
     * 主 repo 遠端記錄的新舊：ok=本次（或 60 秒內）fetch 成功；at=最後一次成功的時間，從未成功時為 null；
     * syncedHead=工作樹已等於 origin/&lt;基準&gt; 時的 commit，沒有同步（分支不同、有修改、不能快轉）時為 null。
     */
    public record Freshness(boolean ok, java.time.Instant at, String syncedHead) {
        public Freshness(boolean ok, java.time.Instant at) { this(ok, at, null); }
    }

    private final java.util.Map<Path, java.time.Instant> fetchedAt = new java.util.concurrent.ConcurrentHashMap<>();
    /** 正以該目錄為工作目錄執行的 agent 數；多任務並行時，主 repo 的工作樹不能在別人讀到一半時換版本。 */
    private static final java.util.Map<Path, Integer> READERS = new java.util.concurrent.ConcurrentHashMap<>();
    public interface Reading extends AutoCloseable { @Override void close(); }
    /** agent 執行期間登記正在讀取的目錄。 */
    public static Reading reading(Path directory) {
        Path key = directory.toAbsolutePath().normalize();
        synchronized (key.toString().intern()) { READERS.merge(key, 1, Integer::sum); }
        return () -> READERS.computeIfPresent(key, (path, count) -> count == 1 ? null : count - 1);
    }
    /** 同一個主 repo 一次只 fetch 一個，避免並行任務互搶 ref 鎖。 */
    private void fetchMain(Path repository, String... args) throws WorkspaceException {
        synchronized (repository.toAbsolutePath().normalize().toString().intern()) { git(repository, args); }
    }

    /**
     * 唯讀節點直接在主 repo 執行，系統不 fetch 的話它們看到的是上一次建工作區時的遠端狀態。
     * #1056：GitHub 上已合併的 PR 看不到，agent 以舊的 origin/dev 推論而猜錯衝突檔。
     * fetch 更新 refs/remotes（--prune 一併移除遠端已刪的分支），之後在安全時把本機基準分支快轉（{@link #fastForwardBase}）；
     * 同一個 repo 一次只 fetch 一個，60 秒內成功過就沿用；失敗只警告，由呼叫端告知 agent 資料可能過時。
     */
    public Freshness refreshOrigin(Path repository, String baseBranch) {
        Path key = repository.toAbsolutePath().normalize();
        synchronized (key.toString().intern()) {
            java.time.Instant last = fetchedAt.get(key);
            java.time.Instant now = java.time.Instant.now();
            boolean ok = true;
            java.time.Instant at = last;
            if (last == null || !last.isAfter(now.minusSeconds(60))) {
                try {
                    git(repository, "fetch", "--quiet", "--prune", "origin");
                    fetchedAt.put(key, now);
                    at = now;
                } catch (WorkspaceException e) {
                    log.warn("fetch 主 repo 失敗，唯讀節點將使用既有的遠端記錄：{}", e.getMessage());
                    ok = false;
                }
            }
            return new Freshness(ok, at, fastForwardBase(repository, baseBranch));
        }
    }

    /**
     * 只 fetch 時工作樹停在舊 commit，唯讀節點讀不到基準新增的檔案（例如新加的 skill）。
     * 只有目前在基準分支、追蹤檔沒有修改、且能 fast-forward 時才快轉；本機有 origin 沒有的 commit，
     * 或未追蹤檔會被覆蓋時 git 會自己拒絕。不符條件就不動，回傳 null，由呼叫端提示 HEAD 可能落後。
     */
    private String fastForwardBase(Path repository, String base) {
        if (base == null || base.isBlank()) return null;
        try {
            String target = gitOutput(repository, "rev-parse", "--verify", "--quiet", "refs/remotes/origin/" + base + "^{commit}");
            if (!base.equals(gitOutput(repository, "symbolic-ref", "--quiet", "--short", "HEAD"))) return null;
            if (!gitOutput(repository, "status", "--porcelain", "--untracked-files=no").isEmpty()) return null;
            if (!target.equals(gitOutput(repository, "rev-parse", "HEAD"))) {
                // 呼叫端持有這個 repo 的鎖；有其他 agent 正在讀時不換工作樹，提示改以 origin/<基準> 為準。
                if (READERS.containsKey(repository.toAbsolutePath().normalize())) return null;
                git(repository, "merge", "--ff-only", "--quiet", target);
            }
            return target;
        } catch (WorkspaceException e) {
            log.warn("主 repo 未快轉到 origin/{}，唯讀節點沿用目前工作樹：{}", base, e.getMessage());
            return null;
        }
    }

    private boolean remoteBranchExists(Path repo, String branch) {
        try {
            gitOutput(repo, "rev-parse", "--verify", "--quiet", "refs/remotes/origin/" + branch);
            return true;
        } catch (WorkspaceException e) {
            return false;
        }
    }

    private void git(Path cwd, String... args) throws WorkspaceException {
        gitOutput(cwd, args);
    }

    private String gitOutput(Path cwd, String... args) throws WorkspaceException {
        return gitOutput(cwd, false, args);
    }

    /** conflictExit=true 時結束碼 1 也接受：merge-tree 有衝突時仍會輸出合併結果的 tree。 */
    private String gitOutput(Path cwd, boolean conflictExit, String... args) throws WorkspaceException {
        return gitOutput(cwd, conflictExit, false, args);
    }

    private String gitOutput(Path cwd, boolean conflictExit, boolean strictUtf8, String... args) throws WorkspaceException {
        byte[] bytes = gitBytes(cwd, conflictExit, args);
        try {
            if (strictUtf8) return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            String out = new String(bytes, StandardCharsets.UTF_8);
            return List.of(args).contains("-z") ? out : out.trim();
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new WorkspaceException("Git 物件不是有效 UTF-8", e);
        }
    }

    private byte[] gitBytes(Path cwd, boolean conflictExit, String... args) throws WorkspaceException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));

        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(cwd.toFile());
            p = pb.start();
            // Git 的換行警告等診斷不能混入 NUL 檔名、物件內容或監控用 diff。
            var process = p;
            var stdout = new java.util.concurrent.FutureTask<>(() -> process.getInputStream().readAllBytes());
            var stderr = new java.util.concurrent.FutureTask<>(() -> process.getErrorStream().readAllBytes());
            Thread.startVirtualThread(stdout);
            Thread.startVirtualThread(stderr);
            if (!p.waitFor(props.gitTimeout().toSeconds(), TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new WorkspaceException("git 逾時：" + String.join(" ", cmd));
            }
            byte[] bytes = stdout.get();
            byte[] errors = stderr.get();
            if (p.exitValue() != 0 && !(conflictExit && p.exitValue() == 1)) {
                throw new WorkspaceException(
                        "git 失敗（結束碼 " + p.exitValue() + "）：" + String.join(" ", cmd)
                    + System.lineSeparator() + new String(errors, StandardCharsets.UTF_8) + new String(bytes, StandardCharsets.UTF_8));
            }
            return bytes;
        } catch (java.util.concurrent.ExecutionException e) {
            throw new WorkspaceException("無法讀取 git 輸出", e);
        } catch (WorkspaceException e) {
            throw e;
        } catch (InterruptedException e) {
            if (p != null) p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new WorkspaceException("git 執行被中斷：" + String.join(" ", cmd), e);
        } catch (IOException e) {
            throw new WorkspaceException("無法執行 git：" + String.join(" ", cmd), e);
        }
    }

    private static void deleteRecursively(Path p) throws IOException {
        try (Stream<Path> walk = Files.walk(p)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path f : paths) {
                try { Files.deleteIfExists(f); }
                catch (java.nio.file.AccessDeniedException readOnly) {
                    // Windows 刪不掉 .git 內唯讀的物件檔才解除；唯讀副本的物件與主 repo 是同一份檔案，不能一律改權限。
                    f.toFile().setWritable(true);
                    Files.deleteIfExists(f);
                }
            }
        }
    }

    public static class WorkspaceException extends Exception {
        public WorkspaceException(String message) { super(message); }
        public WorkspaceException(String message, Throwable cause) { super(message, cause); }
    }

    // ------------------------------------------------------------------ 變更稽核

    /** 工作樹和起始 commit 的實際差異，包含未追蹤檔，不寫入 index，也不執行外部 diff。 */
    public String implementationDiff(String taskId, String base) throws WorkspaceException {
        if (base == null || !base.matches("[0-9a-f]{40,64}"))
            throw new WorkspaceException("缺少實作起始版本", null);
        Path ws = pathFor(taskId);
        var patch = new StringBuilder(gitOutput(ws,false,true,"--no-replace-objects","-c","core.quotePath=false",
                "diff","--no-ext-diff","--no-textconv","--full-index","--no-renames",base,"--"));
        String untracked = gitOutput(ws,false,true,"ls-files","--others","--exclude-standard","-z");
        for (String path : untracked.split("\u0000")) {
            if (path.isEmpty()) continue;
            Path file = ws.resolve(path);
            if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(file))
                throw new WorkspaceException("未追蹤項目無法核對", null);
            var addition = gitOutput(ws,true,true,"-c","core.quotePath=false","diff","--no-index",
                    "--no-ext-diff","--no-textconv","--full-index","--","/dev/null",path);
            if (addition.lines().noneMatch(line -> line.startsWith("diff --git "))) throw new WorkspaceException("新增檔案差異不可用", null);
            patch.append('\n').append(addition);
        }
        return patch.toString();
    }

    /** 與提交時間無關的 Git 可見來源集合，含未追蹤檔，不呼叫 filter 或讀取 symlink 目標。 */
    public String sourceDigest(String taskId) throws Exception {
        Path root = pathFor(taskId).toRealPath();
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        String paths = gitOutput(root,false,true,"ls-files","--cached","--others","--exclude-standard","-z");
        long bytes = 0;
        byte[] buf = new byte[65536];
        for (String name : new java.util.TreeSet<>(java.util.Arrays.asList(paths.split("\0")))) {
            if (name.isEmpty() || name.startsWith(".ai-team-ops/")) continue;
            Path file = root.resolve(name).normalize();
            if (!file.startsWith(root) || !file.getParent().toRealPath().equals(file.getParent()))
                throw new java.io.IOException("來源路徑不可核實");
            digest.update(name.getBytes(StandardCharsets.UTF_8));
            digest.update((byte)0);
            if (Files.notExists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                digest.update((byte)0);
                continue;
            }
            if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new java.io.IOException("來源含非一般檔案");
            digest.update((byte)(Files.isExecutable(file) ? 2 : 1));
            var content = java.security.MessageDigest.getInstance("SHA-256");
            try (var in = Files.newInputStream(file,java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                for (int n; (n=in.read(buf))!=-1;) {
                    if ((bytes+=n)>512L*1024*1024 || Thread.currentThread().isInterrupted())
                        throw new java.io.IOException("來源核實超出預算");
                    content.update(buf,0,n);
                }
            }
            digest.update(content.digest());
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }

    public String headSha(String taskId) throws WorkspaceException {
        return gitOutput(pathFor(taskId), "rev-parse", "HEAD");
    }

    public String origin(String taskId) throws WorkspaceException { return gitOutput(pathFor(taskId), "remote", "get-url", "origin"); }
    /** 服務配置的主 repo 的 origin；GitHub issue 指令在建任務前用它找 owner/repo。 */
    public String repositoryOrigin(Path repository) throws WorkspaceException { return gitOutput(repository, "remote", "get-url", "origin"); }
    public String currentBranch(String taskId) throws WorkspaceException { return gitOutput(pathFor(taskId), "branch", "--show-current"); }
    public boolean clean(String taskId) throws WorkspaceException { return gitOutput(pathFor(taskId), "status", "--porcelain").isBlank(); }
    public String baseBranch(String taskId) throws WorkspaceException { return gitOutput(pathFor(taskId), "config", "--get", BASE_BRANCH_CONFIG_KEY); }
    public List<String> auditPaths(String taskId, String before) throws WorkspaceException {
        String committed = gitOutput(pathFor(taskId), "diff", "--no-renames", "--name-only", "-z", before, "HEAD");
        String dirty = gitOutput(pathFor(taskId), "diff", "--no-renames", "--name-only", "-z", "HEAD");
        String untracked = gitOutput(pathFor(taskId), "ls-files", "--others", "--exclude-standard", "-z");
        List<String> history = gitOutput(pathFor(taskId), "rev-list", "--max-count=101", before + "..HEAD").lines().filter(s -> !s.isBlank()).toList();
        if (history.size() > 100) throw new WorkspaceException("單階段新增 commit 超過稽核上限 100，禁止略過查核");
        List<String> changes = new ArrayList<>(List.of(committed, dirty, untracked));
        for (String commit : history) changes.add(gitOutput(pathFor(taskId), "diff-tree", "--root", "-m", "--no-commit-id", "--no-renames", "--name-only", "-r", "-z", commit));
        return changes.stream().flatMap(s -> java.util.Arrays.stream(s.split("\u0000"))).filter(s -> !s.isEmpty()).distinct().toList();
    }

    /**
     * 兩個 commit 之間實際變動的檔案路徑。
     *
     * 這是沙箱之外的第二道防線，存在的理由是實測發現的一個漏洞：
     * 沙箱把 src/main 釘成唯讀，但 .git 必須可寫（QA 要 commit 自己補的測試）。
     * `git checkout <舊commit> -- src/main` 會因為寫不了工作樹而報錯，
     * **但 index 已經被改掉了** —— 接著 commit 就能把產品程式碼的舊版本送進 PR，
     * 全程沒有寫過 src/main 一個位元組。
     *
     * 檔案系統擋不住索引，所以由 orchestrator 事後核對實際進了哪些路徑。
     */
    public List<String> changedPathsBetween(String taskId, String fromSha, String toSha)
            throws WorkspaceException {
        // --no-renames：把檔案改名搬進允許路徑時，原路徑也要列出（沿用沙箱部署的判定靠這份清單）。
        String out = gitOutput(pathFor(taskId), "-c", "core.quotePath=false", "diff", "--name-only", "--no-renames",
                fromSha + ".." + toSha);
        return out.lines().filter(s -> !s.isBlank()).toList();
    }

    /**
     * 工作區裡相對於基準分支多出來的 commit（最新在前）。
     *
     * 用來判斷「agent 是不是其實已經把事情做完了」。
     * 這在回報階段失敗時特別重要：程式碼可能已經寫好並 commit，
     * 只是最後那份結構化輸出沒通過驗證 —— 那不該讓整輪工作被丟掉。
     */
    public List<String> commitsSinceBase(String taskId) throws WorkspaceException {
        Path ws = pathFor(taskId);
        String baseSha = gitOutput(ws, "config", "--local", "--get", BASE_SHA_CONFIG_KEY);
        if (baseSha.isBlank()) {
            throw new WorkspaceException("工作區沒有記錄基準 commit，無法判斷有哪些新 commit");
        }
        String out = gitOutput(ws, "log", "--oneline", baseSha + "..HEAD");
        return out.lines().filter(s -> !s.isBlank()).toList();
    }

    /**
     * 工作區相對建立時基準 commit 已提交的變更檔案，由系統查得而非 agent 自陳；給驗收者對照，也用來判定純文件變更。
     * `--no-renames`：把程式檔改名搬進 docs/ 時，刪除端（原程式路徑）也會列出，不會被誤判成純文件。
     * `core.quotePath=false`：中文檔名照原字輸出，不被轉成八進位跳脫而對不上路徑規則。
     */
    public List<String> changedPathsSinceBase(String taskId) throws WorkspaceException {
        Path ws = pathFor(taskId);
        String baseSha = gitOutput(ws, "config", "--local", "--get", BASE_SHA_CONFIG_KEY);
        if (baseSha.isBlank()) throw new WorkspaceException("工作區沒有記錄基準 commit，無法列出變更檔案");
        return gitOutput(ws, "-c", "core.quotePath=false", "diff", "--name-only", "--no-renames", baseSha + "..HEAD")
                .lines().filter(s -> !s.isBlank()).toList();
    }

    /**
     * 指定 commit 的完整檔案樹，每筆為「mode 物件雜湊<TAB>路徑」，依 git 排序；獨立驗證以此計算各指令的輸入指紋。
     * 用已提交的物件而不是工作目錄檔案，未提交或被忽略的產物不影響指紋。
     */
    public List<String> treeEntries(String taskId, String commit) throws WorkspaceException {
        return treeEntries(pathFor(taskId),commit);
    }

    public List<String> treeEntries(Path cwd, String commit) throws WorkspaceException {
        if (commit == null || !commit.matches("[0-9a-f]{40,64}")) throw new WorkspaceException("無效 commit：" + commit);
        List<String> entries = new ArrayList<>();
        for (String raw : gitOutput(cwd, "--no-replace-objects", "ls-tree", "-r", "-z", "--full-tree", commit).split("\u0000")) {
            if (raw.isEmpty()) continue;
            int tab = raw.indexOf('\t');
            String[] meta = tab < 0 ? new String[0] : raw.substring(0, tab).split(" ");
            if (meta.length != 3) throw new WorkspaceException("無法解析 git ls-tree 輸出");
            entries.add(meta[0] + " " + meta[2] + raw.substring(tab));
        }
        return List.copyOf(entries);
    }

    public record FileIdentity(String path, String before, String after) {
        public boolean unchanged() { return before.equals(after); }
    }
    public String readCommittedText(String taskId, String commit, String path, int maxBytes) throws WorkspaceException {
        return readCommittedText(pathFor(taskId), commit, path, maxBytes);
    }

    /** 任務基準 commit 到指定 commit 之間，單一檔案的 unified diff（給人審閱用，不做判定）。基準未記錄時拋 WorkspaceException。 */
    public String fileDiffSinceBase(String taskId, String commit, String path) throws WorkspaceException {
        return fileDiff(taskId, null, commit, path);
    }

    /** 任務基準 commit（{@code from} 為 null 時）或指定 commit 到 {@code commit} 之間，單一檔案的 unified diff。 */
    public String fileDiff(String taskId, String from, String commit, String path) throws WorkspaceException {
        Path ws = pathFor(taskId);
        if (from == null) {
            from = gitOutput(ws, "config", "--local", "--get", BASE_SHA_CONFIG_KEY);
            if (from.isBlank()) throw new WorkspaceException("工作區沒有記錄基準 commit，無法列出差異");
        } else if (!from.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw new WorkspaceException("無效的起點 commit");
        return gitOutput(ws, "-c", "core.quotePath=false", "diff", "--no-color", "--no-ext-diff", from.trim() + ".." + commit, "--", path);
    }
    /**
     * 讀主 repo 遠端基準（refs/remotes/origin/&lt;基準&gt;）已提交的檔案，不看工作樹。
     * 主 repo 的工作樹可能因為有修改或分歧而沒快轉，用它判斷「專案目前有什麼」會落後（例如 PR 已合併卻判成未就緒）。
     * 檔案不存在時拋 WorkspaceException。
     */
    public String readBaseText(Path repository, String baseBranch, String path, int maxBytes) throws WorkspaceException {
        if (baseBranch == null || !baseBranch.matches("[A-Za-z0-9._/-]{1,200}") || baseBranch.contains(".."))
            throw new WorkspaceException("無效的基準分支：" + baseBranch);
        String commit = gitOutput(repository, "rev-parse", "--verify", "--quiet", "refs/remotes/origin/" + baseBranch + "^{commit}");
        return readCommittedText(repository, commit, path, maxBytes);
    }

    /** 更新共用配置時必須實際取得來源分支，不能沿用離線快取。 */
    public String fetchBaseHead(Path repository, String branch) throws WorkspaceException {
        if (branch == null || !branch.matches("[A-Za-z0-9._/-]{1,200}") || branch.contains(".."))
            throw new WorkspaceException("無效的基準分支");
        String ref = "refs/heads/" + branch;
        fetchMain(repository, "fetch", "--quiet", "--no-tags", "origin", "+" + ref + ":refs/remotes/origin/" + branch);
        return gitOutput(repository, "rev-parse", "--verify", "refs/remotes/origin/" + branch + "^{commit}");
    }

    public String knowledgeHead(Path ws) throws WorkspaceException {
        return gitOutput(ws, "--no-replace-objects", "rev-parse", "--verify", "HEAD^{commit}");
    }

    public String readCommittedText(Path ws, String commit, String path, int maxBytes) throws WorkspaceException {
        if (!commit.matches("[0-9a-f]{40}|[0-9a-f]{64}") || !com.zipe.aiteam.flow.FileComparison.safePath(path))
            throw new WorkspaceException("無效的 Git commit 或檔案路徑");
        if (!"commit".equals(gitOutput(ws, "--no-replace-objects", "cat-file", "-t", commit)))
            throw new WorkspaceException("比對版本不是 Git commit");
        String entry = fileIdentity(ws, commit, path, true);
        if (entry.isEmpty()) throw new WorkspaceException("指定版本沒有檔案：" + path);
        String blob = entry.substring(entry.lastIndexOf(' ') + 1);
        String size = gitOutput(ws, "--no-replace-objects", "cat-file", "-s", blob);
        if (!size.matches("[0-9]{1,10}") || Long.parseLong(size) > maxBytes)
            throw new WorkspaceException("檔案超過比對大小上限：" + path);
        return gitOutput(ws, false, true, "--no-replace-objects", "cat-file", "blob", blob);
    }

    public void requireAncestor(String taskId, String base, String head) throws WorkspaceException {
        requireAncestor(pathFor(taskId), base, head);
    }

    public List<String> committedChanges(Path repo, String base, String head) throws WorkspaceException {
        requireAncestor(repo, base, head);
        String paths = gitOutput(repo, false, true, "--no-replace-objects", "diff", "--no-ext-diff",
                "--no-textconv", "--name-only", "-z", "--no-renames", base, head, "--");
        return java.util.Arrays.stream(paths.split("\0")).filter(p -> !p.isEmpty()).toList();
    }

    public byte[] committedImage(Path repo, String head, String path, int max) throws WorkspaceException {
        return committedFile(repo,head,path,max);
    }

    public record DeliveryFile(String mode, byte[] bytes) {}
    public DeliveryFile deliveryFile(Path repo, String head, String path, int max) throws WorkspaceException {
        if (!head.matches("[0-9a-f]{40}|[0-9a-f]{64}") || !com.zipe.aiteam.flow.FileComparison.safePath(path))
            throw new WorkspaceException("無效交付版本或路徑");
        String entry = fileIdentity(repo,head,path,true);
        if (entry.isEmpty()) return new DeliveryFile("deleted",null);
        return new DeliveryFile(entry.substring(0,6),readBlob(repo,entry.substring("100644 blob ".length()),max));
    }

    public byte[] committedFile(Path repo, String head, String path, int max) throws WorkspaceException {
        if (!head.matches("[0-9a-f]{40}|[0-9a-f]{64}") || !com.zipe.aiteam.flow.FileComparison.safePath(path))
            throw new WorkspaceException("無效物件版本或路徑");
        String entry = fileIdentity(repo, head, path, true);
        if (!entry.startsWith("100644 blob ")) throw new WorkspaceException("缺少一般檔案");
        return readBlob(repo,entry.substring("100644 blob ".length()),max);
    }

    private byte[] readBlob(Path repo, String blob, int max) throws WorkspaceException {
        long size = Long.parseLong(gitOutput(repo, "--no-replace-objects", "cat-file", "-s", blob));
        if (size > max) throw new WorkspaceException("檔案過大");
        byte[] bytes = gitBytes(repo, false, "--no-replace-objects", "cat-file", "blob", blob);
        try {
            var digest=java.security.MessageDigest.getInstance(blob.length()==40?"SHA-1":"SHA-256");
            digest.update(("blob "+size+"\0").getBytes(StandardCharsets.US_ASCII));
            if (bytes.length!=size || !java.util.HexFormat.of().formatHex(digest.digest(bytes)).equals(blob))
                throw new WorkspaceException("檔案與 Git 物件不符");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new WorkspaceException("無法核對 Git 物件",e);
        }
        return bytes;
    }

    private void requireAncestor(Path repo, String base, String head) throws WorkspaceException {
        if (!base.matches("[0-9a-f]{40}|[0-9a-f]{64}") || !head.matches("[0-9a-f]{40}|[0-9a-f]{64}"))
            throw new WorkspaceException("無效的 Git 比對基準或最終版本");
        String common = gitOutput(repo, "--no-replace-objects", "merge-base", base, head);
        if (!base.equals(common)) throw new WorkspaceException("Git 比對基準不是最終版本的祖先");
    }

    /** 只讀 Git 物件，不讀檔案內容、不執行 diff driver，路徑一律按字面值解讀。 */
    public List<FileIdentity> compareFiles(String taskId, String base, String head, List<String> paths) throws WorkspaceException {
        return compareFiles(pathFor(taskId), base, head, paths);
    }

    public List<FileIdentity> compareFiles(Path ws, String base, String head, List<String> paths) throws WorkspaceException {
        if (base == null || head == null || !base.matches("[0-9a-f]{40,64}") || !head.matches("[0-9a-f]{40,64}"))
            throw new WorkspaceException("缺少有效的實作前 Git 版本，不能以目前版本補作比較基準");
        for (String ref : List.of(base, head))
            if (!"commit".equals(gitOutput(ws, "--no-replace-objects", "cat-file", "-t", ref))) throw new WorkspaceException("比較基準不是 Git commit");
        if (paths.isEmpty() || paths.size() > 100) throw new WorkspaceException("檔案比對須指定 1 到 100 個檔案");
        List<FileIdentity> result = new ArrayList<>();
        for (String path : paths) {
            if (!com.zipe.aiteam.flow.FileComparison.safePath(path)) throw new WorkspaceException("無效比較路徑：" + path);
            String before = fileIdentity(ws, base, path, true);
            if (before.isEmpty()) throw new WorkspaceException("實作前版本沒有指定檔案，不能證明保持不變：" + path);
            result.add(new FileIdentity(path, before, fileIdentity(ws, head, path, false)));
        }
        return List.copyOf(result);
    }
    /** 只核對已提交的樹，鏡像的產生仍由原沙箱內的授權實作角色負責。 */
    public void verifySkillMirror(String taskId, String head, com.zipe.aiteam.flow.TeamDefinition.SkillPolicy policy,
                                  com.zipe.aiteam.flow.FlowRun.SkillProposalLink proposal) throws WorkspaceException {
        if (proposal == null || policy == null || policy.mirrorDirectory() == null) return;
        String suffix = "/" + proposal.name() + "/SKILL.md";
        String source = policy.directory() + suffix, mirror = policy.mirrorDirectory() + suffix;
        String base = baseSha(taskId);
        if (!base.matches("[0-9a-f]{40,64}") || !head.matches("[0-9a-f]{40,64}")
                || !proposal.name().matches("[a-z0-9-]{2,40}")) throw new WorkspaceException("技能比對基準無效");
        Path ws = pathFor(taskId);
        String original = fileIdentity(ws, base, mirror, true);
        if (!original.isEmpty() && !original.equals(fileIdentity(ws, base, source, true)))
            throw new WorkspaceException("基準版本已有不同的技能副本，須保留並釐清衝突：" + mirror);
        String actual = fileIdentity(ws, head, source, true);
        if (actual.isEmpty() || !actual.equals(fileIdentity(ws, head, mirror, true)))
            throw new WorkspaceException("技能來源與副本缺少或不一致：" + mirror);
    }

    private String fileIdentity(Path ws, String ref, String path, boolean requireRegular) throws WorkspaceException {
        String entry = gitOutput(ws, "--no-replace-objects", "--literal-pathspecs", "ls-tree", "-z", ref, "--", path);
        if (entry.isEmpty()) return "";
        int tab = entry.indexOf('\t');
        if (tab < 0 || (requireRegular && !(entry.startsWith("100644 blob ") || entry.startsWith("100755 blob "))))
            throw new WorkspaceException("比較路徑必須是一般版控檔案，不接受目錄、symlink 或子模組：" + path);
        return entry.substring(0, tab);
    }

    // ------------------------------------------------------------------ 未提交的修改

    /** 相對 HEAD 修改、刪除或新增（未追蹤、未忽略）的檔案，排序後回傳；乾淨時為空。 */
    public List<String> uncommittedPaths(String taskId) throws WorkspaceException {
        Path ws = pathFor(taskId);
        String dirty = gitOutput(ws, "diff", "--no-renames", "--name-only", "-z", "HEAD");
        String untracked = gitOutput(ws, "ls-files", "--others", "--exclude-standard", "-z");
        return java.util.stream.Stream.of(dirty, untracked)
                .flatMap(s -> java.util.Arrays.stream(s.split("\u0000")))
                .filter(s -> !s.isEmpty()).distinct().sorted().toList();
    }

    /** 目前未提交檔案各自的內容狀態（見 {@link #contentStates}）；用來分辨之後的變更是不是新做的。 */
    public Map<String, String> uncommittedStates(String taskId) throws WorkspaceException {
        return contentStates(taskId, uncommittedPaths(taskId));
    }

    /** 指定路徑在工作樹的內容狀態：一般檔案是 blob 雜湊，symlink 記目標，不存在記 "-"。 */
    public Map<String, String> contentStates(String taskId, java.util.Collection<String> paths) throws WorkspaceException {
        Path ws = pathFor(taskId);
        Map<String, String> states = new java.util.TreeMap<>();
        for (String path : paths) {
            Path file = ws.resolve(path);
            try {
                if (Files.isSymbolicLink(file)) states.put(path, "link:" + Files.readSymbolicLink(file));
                else if (Files.isRegularFile(file)) states.put(path, gitOutput(ws, "hash-object", "--", path));
                else states.put(path, Files.exists(file) ? "other" : "-");
            } catch (IOException e) {
                throw new WorkspaceException("無法讀取檔案狀態：" + path, e);
            }
        }
        return states;
    }

    /**
     * 未提交修改的內容指紋：HEAD、已追蹤檔的完整差異、每個未追蹤檔的內容雜湊。
     * 停止訊息的「保存並承接」按鈕綁定這個值：訊息貼出後內容若又變動，按鈕就失效，
     * 避免使用者同意的是 A、系統實際保存的是 B。
     */
    public String uncommittedFingerprint(String taskId) throws WorkspaceException {
        Path ws = pathFor(taskId);
        StringBuilder material = new StringBuilder(headSha(taskId)).append('\n')
                .append(gitOutput(ws, "diff", "--no-renames", "--binary", "HEAD")).append('\n');
        String untracked = gitOutput(ws, "ls-files", "--others", "--exclude-standard", "-z");
        for (String path : untracked.split("\u0000")) {
            if (path.isEmpty()) continue;
            material.append(path).append('\u0000').append(gitOutput(ws, "hash-object", "--", path)).append('\n');
        }
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(material.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new WorkspaceException("無法計算未提交修改的指紋", e);
        }
    }

    /**
     * 以工作區設定的身分 commit 指定路徑（含刪除與新增），回傳新的 HEAD。
     * 停用 repository 自帶的 hooks：這是系統代使用者保存，不讓專案腳本在 orchestrator 身分下執行。
     */
    /** 把指定的未提交路徑還原成 HEAD：HEAD 有的改回 HEAD 版本，沒有的刪除；不建立 commit。 */
    public void revertPaths(String taskId, List<String> paths) throws WorkspaceException {
        if (paths == null || paths.isEmpty()) return;
        Path ws = pathFor(taskId).toAbsolutePath().normalize();
        List<String> unstage = new ArrayList<>(List.of("rm", "--cached", "-r", "--quiet", "--ignore-unmatch", "--"));
        unstage.addAll(paths);
        git(ws, unstage.toArray(String[]::new));
        List<String> list = new ArrayList<>(List.of("ls-tree", "-z", "--name-only", "-r", "HEAD", "--"));
        list.addAll(paths);
        java.util.Set<String> tracked = java.util.Arrays.stream(gitOutput(ws, list.toArray(String[]::new)).split("\u0000"))
                .filter(s -> !s.isEmpty()).collect(java.util.stream.Collectors.toSet());
        if (!tracked.isEmpty()) {
            List<String> checkout = new ArrayList<>(List.of("checkout", "HEAD", "--"));
            checkout.addAll(tracked);
            git(ws, checkout.toArray(String[]::new));
        }
        try {
            for (String p : paths) {
                if (tracked.contains(p)) continue;
                Path file = ws.resolve(p).normalize();
                if (!file.startsWith(ws) || file.equals(ws) || file.startsWith(ws.resolve(".git")))
                    throw new WorkspaceException("拒絕刪除工作區外的路徑：" + p);
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            throw new WorkspaceException("還原未提交檔案失敗：" + e.getMessage(), e);
        }
    }

    /** 把指定路徑改回建立工作區時的基準版本（基準沒有的就刪除）並提交；沒有差異時不建 commit，回傳 null。 */
    public String resetPathsToBase(String taskId, List<String> paths, String message) throws WorkspaceException {
        if (paths == null || paths.isEmpty()) return null;
        Path ws = pathFor(taskId);
        String baseSha = gitOutput(ws, "config", "--local", "--get", BASE_SHA_CONFIG_KEY);
        if (baseSha.isBlank()) throw new WorkspaceException("工作區沒有記錄基準 commit，無法還原路徑");
        List<String> list = new ArrayList<>(List.of("ls-tree", "-z", "--name-only", "-r", baseSha, "--"));
        list.addAll(paths);
        java.util.Set<String> inBase = java.util.Arrays.stream(gitOutput(ws, list.toArray(String[]::new)).split("\u0000"))
                .filter(s -> !s.isEmpty()).collect(java.util.stream.Collectors.toSet());
        List<String> remove = paths.stream().filter(p -> !inBase.contains(p)).toList();
        if (!remove.isEmpty()) {
            List<String> rm = new ArrayList<>(List.of("rm", "-r", "--quiet", "--ignore-unmatch", "--"));
            rm.addAll(remove);
            git(ws, rm.toArray(String[]::new));
        }
        if (!inBase.isEmpty()) {
            List<String> checkout = new ArrayList<>(List.of("checkout", baseSha, "--"));
            checkout.addAll(inBase);
            git(ws, checkout.toArray(String[]::new));
        }
        // rm 與 checkout 都已寫入 index；不再 add，已刪除的路徑當 pathspec 會失敗。
        if (gitOutput(ws, "diff", "--cached", "--name-only").isBlank()) return null;
        git(ws, "-c", "core.hooksPath=/dev/null", "commit", "--no-verify", "-m", message);
        return headSha(taskId);
    }

    public String commitPaths(String taskId, List<String> paths, String message) throws WorkspaceException {
        if (paths == null || paths.isEmpty()) throw new WorkspaceException("沒有要保存的檔案");
        Path ws = pathFor(taskId);
        List<String> add = new ArrayList<>(List.of("add", "-A", "--"));
        add.addAll(paths);
        git(ws, add.toArray(String[]::new));
        git(ws, "-c", "core.hooksPath=/dev/null", "commit", "--no-verify", "-m", message);
        return headSha(taskId);
    }

    static final String EXCLUDE_BEGIN = "# >>> ai-team 操作輸出目錄（系統管理，勿手改）";
    static final String EXCLUDE_END = "# <<< ai-team 操作輸出目錄";

    /**
     * 把固定操作宣告的輸出目錄寫進本工作區的 .git/info/exclude（只在本機，不會被 commit），回傳實際排除的目錄。
     * #1044：QA 把 docs-site 複製到 target/qa-docs 建置，產品 repo 沒忽略 target/，寫入範圍稽核把副本的
     * package-lock.json 當成修改受保護檔案；「保存並承接」也會把副本 commit 進去。不要求每個專案自己改 .gitignore。
     * 目錄底下有任何被追蹤的檔案就不排除（fail closed），避免把真正的原始碼從稽核與提交裡藏起來。
     * 每次呼叫重寫整個管理區塊，可重複執行；使用者自己在 exclude 寫的其他內容保留。
     */
    public List<String> excludeOutputDirs(String taskId, java.util.Collection<String> dirs) throws WorkspaceException {
        Path ws = pathFor(taskId);
        List<String> excluded = untrackedOutputDirs(ws, dirs);
        try {
            Path file = ws.resolve(".git/info/exclude");
            Files.createDirectories(file.getParent());
            List<String> kept = new ArrayList<>();
            boolean inside = false;
            for (String line : Files.exists(file) ? Files.readAllLines(file, StandardCharsets.UTF_8) : List.<String>of()) {
                if (line.equals(EXCLUDE_BEGIN)) inside = true;
                else if (line.equals(EXCLUDE_END)) inside = false;
                else if (!inside) kept.add(line);
            }
            if (!excluded.isEmpty()) {
                kept.add(EXCLUDE_BEGIN);
                excluded.forEach(d -> kept.add("/" + d + "/"));
                kept.add(EXCLUDE_END);
            }
            Files.write(file, kept, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new WorkspaceException("無法更新工作區的 .git/info/exclude", e);
        }
        return List.copyOf(excluded);
    }

    /**
     * 宣告的操作輸出目錄中，底下沒有任何 git 追蹤檔的安全相對目錄（排序後回傳）。排除稽核與沙箱略過唯讀釘選共用這個判斷。
     * 每次都重新問 git，不讀 .git/info/exclude：限寫節點可以寫 .git，不能讓 agent 改那個檔來解除保護。
     */
    public List<String> untrackedOutputDirs(Path ws, java.util.Collection<String> dirs) throws WorkspaceException {
        List<String> result = new ArrayList<>();
        for (String dir : new java.util.TreeSet<>(dirs)) {
            if (dir == null || !dir.matches("[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)*")
                    || java.util.Arrays.stream(dir.split("/")).anyMatch(s -> s.equals(".") || s.equals(".."))
                    || dir.startsWith(".git")) continue;
            if (!gitOutput(ws, "ls-files", "-z", "--", dir).isEmpty()) continue;
            result.add(dir);
        }
        return List.copyOf(result);
    }

    // ------------------------------------------------------------------ 已開 PR 的基準同步

    /**
     * 基準合併的起點。
     *
     * @param baseSha   合併進來的基準分支最新 commit
     * @param conflicts 文字衝突的檔案；空清單代表 git 已自動合併並由系統 commit
     * @param upToDate  基準已包含在 HEAD 裡，沒有要合併的東西
     */
    public record BaseMerge(String baseSha, List<String> conflicts, boolean upToDate) {}

    /**
     * 把基準分支的最新 commit 合併進任務分支（已開 PR 衝突同步，#1056）。
     * 只用一般 merge，不 rebase、不改寫既有 commit，推回原 PR 才會是 fast-forward。
     * 有衝突時保留合併中的狀態給實作角色解；沒有衝突時以系統身分直接 commit。
     * 停用 repository 自帶的 hooks，理由同 {@link #commitPaths}。
     */
    public BaseMerge mergeBase(String taskId, Path repository, String base, String expectedHead) throws WorkspaceException {
        Path ws = pathFor(taskId);
        if (!headSha(taskId).equals(expectedHead)) throw new WorkspaceException("工作區 HEAD 不是已發布的 commit，拒絕同步：預期 " + expectedHead);
        if (!clean(taskId)) throw new WorkspaceException("工作區有未提交的修改，拒絕同步");
        // 同步一定要最新基準：fetch 失敗就停，不用舊記錄合併出一個仍然衝突的結果。
        fetchMain(repository, "fetch", "--quiet", "--prune", "origin");
        git(ws, "fetch", "--quiet", repository.toString(), "refs/remotes/origin/" + base);
        String baseSha = gitOutput(ws, "rev-parse", "FETCH_HEAD");
        try {
            git(ws, "merge-base", "--is-ancestor", baseSha, "HEAD");
            return new BaseMerge(baseSha, List.of(), true);
        } catch (WorkspaceException notAncestor) {
            // 基準有新 commit，往下合併。
        }
        try {
            git(ws, "-c", "core.hooksPath=/dev/null", "merge", "--no-ff", "--no-commit", baseSha);
        } catch (WorkspaceException e) {
            if (!Files.exists(ws.resolve(".git/MERGE_HEAD"))) throw e;
        }
        List<String> conflicts = java.util.Arrays.stream(gitOutput(ws, "-c", "core.quotePath=false", "diff", "--name-only", "--diff-filter=U", "-z").split("\u0000"))
                .filter(s -> !s.isEmpty()).distinct().sorted().toList();
        if (conflicts.isEmpty())
            git(ws, "-c", "core.hooksPath=/dev/null", "commit", "--no-verify", "--no-edit");
        git(ws, "config", BASE_SHA_CONFIG_KEY, baseSha);
        return new BaseMerge(baseSha, conflicts, false);
    }

    /**
     * 同步輪的實作角色實際改了哪些檔案：工作目錄（含已提交）與 git 自動合併結果的差異，加上未追蹤檔。
     * 不能用一般的 {@link #auditPaths}：以原 PR commit 為起點會把基準帶進來的全部變更算成角色的修改，
     * 基準剛好改過受保護或禁止的路徑時（例如 .claude/**）就會被誤判越權。
     */
    public List<String> pathsChangedFromAutoMerge(String taskId, String parentHead, String baseSha) throws WorkspaceException {
        Path ws = pathFor(taskId);
        String auto = autoMergeTree(ws, parentHead, baseSha);
        String changed = gitOutput(ws, "diff", "--no-renames", "--name-only", "-z", auto);
        String untracked = gitOutput(ws, "ls-files", "--others", "--exclude-standard", "-z");
        return java.util.stream.Stream.of(changed, untracked)
                .flatMap(s -> java.util.Arrays.stream(s.split("\u0000")))
                .filter(s -> !s.isEmpty()).distinct().sorted().toList();
    }

    /** git 自動合併兩個 commit 的結果 tree；有衝突時衝突檔內含衝突標記（merge-tree 此時結束碼為 1）。 */
    private String autoMergeTree(Path ws, String parentHead, String baseSha) throws WorkspaceException {
        String tree = gitOutput(ws, true, "merge-tree", "--write-tree", "--no-messages", parentHead, baseSha).lines().findFirst().orElse("");
        if (!tree.matches("[0-9a-f]{40,64}")) throw new WorkspaceException("無法取得自動合併的結果");
        return tree;
    }

    /** 工作區記錄的基準 commit（{@link #BASE_SHA_CONFIG_KEY}）；合併基準後會更新。 */
    public String baseSha(String taskId) throws WorkspaceException {
        return gitOutput(pathFor(taskId), "config", "--local", "--get", BASE_SHA_CONFIG_KEY);
    }

    /**
     * 動手前同步有衝突、角色已改好檔案但沙箱不能寫 .git 時，由系統代為提交合併 commit（連同本輪其他未提交修改）。
     * 沒有合併中時不做事；衝突檔仍有衝突標記時不提交，回傳原因。
     */
    public String finishMerge(String taskId, List<String> conflicts, String message) throws WorkspaceException {
        Path ws = pathFor(taskId);
        if (!Files.exists(ws.resolve(".git/MERGE_HEAD"))) return null;
        java.util.regex.Pattern marker = java.util.regex.Pattern.compile("^(<<<<<<<|>>>>>>>)( |$)|^=======$", java.util.regex.Pattern.MULTILINE);
        for (String path : conflicts) {
            Path file = ws.resolve(path).normalize();
            if (!file.startsWith(ws) || !Files.isRegularFile(file)) continue;
            try {
                if (marker.matcher(Files.readString(file, StandardCharsets.UTF_8)).find()) return "衝突檔仍有衝突標記：" + path;
            } catch (IOException e) {
                throw new WorkspaceException("無法讀取衝突檔：" + path, e);
            }
        }
        List<String> dirty = uncommittedPaths(taskId);
        if (dirty.isEmpty()) git(ws, "-c", "core.hooksPath=/dev/null", "commit", "--no-verify", "--no-edit");
        else commitPaths(taskId, dirty, message);
        return null;
    }

    /**
     * 動手前同步（BaseSync）有衝突的那一輪結束後由系統核對，不採信自陳；回傳不通過的原因，通過時為 null。
     * 與 {@link #mergeProblem} 不同，合併 commit 之後可以有本輪工作的其他 commit：只要求合併已完成、
     * 合併前的 commit 與基準 commit 都還在 HEAD 的歷史裡（沒有 rebase、reset 或放棄合併），且衝突檔沒有殘留衝突標記。
     */
    public String syncProblem(String taskId, String parentHead, String baseSha, List<String> conflicts) throws WorkspaceException {
        Path ws = pathFor(taskId);
        if (Files.exists(ws.resolve(".git/MERGE_HEAD"))) return "合併尚未完成（仍有 MERGE_HEAD），需要解完衝突後 git commit --no-edit";
        for (String ref : List.of(parentHead, baseSha)) {
            try {
                git(ws, "merge-base", "--is-ancestor", ref, "HEAD");
            } catch (WorkspaceException e) {
                return "HEAD 的歷史不包含 " + ref + "：合併被放棄或改寫（不可 rebase、reset 或 git merge --abort）";
            }
        }
        for (String path : conflicts) {
            String markers = gitOutput(ws, true, "--literal-pathspecs", "grep", "-n", "-E", "^(<<<<<<<|>>>>>>>)( |$)|^=======$", "HEAD", "--", path);
            if (!markers.isBlank()) return "衝突檔仍有衝突標記：" + path;
        }
        return null;
    }

    /** 同步無法開始時放棄合併中的狀態，讓工作區回到已發布的 commit；沒有合併中時不做事。 */
    public void abortMerge(String taskId) throws WorkspaceException {
        if (Files.exists(pathFor(taskId).resolve(".git/MERGE_HEAD"))) git(pathFor(taskId), "merge", "--abort");
    }

    /**
     * 實作角色解完衝突後由系統核對，不採信自陳；回傳不通過的原因，通過時為 null。
     * 合併 commit 的兩個上層必須是原 PR 的 commit 與基準 commit，沒有殘留衝突標記，
     * 而且相對 git 自動合併的結果只動了衝突檔。
     */
    public String mergeProblem(String taskId, String parentHead, String baseSha, List<String> conflicts) throws WorkspaceException {
        Path ws = pathFor(taskId);
        if (Files.exists(ws.resolve(".git/MERGE_HEAD"))) return "合併尚未完成（仍有 MERGE_HEAD），需要解完衝突後 git commit --no-edit";
        if (!clean(taskId)) return "工作區有未提交的修改";
        List<String> line = List.of(gitOutput(ws, "rev-list", "--parents", "-n", "1", "HEAD").split(" "));
        if (line.size() != 3 || !line.get(1).equals(parentHead) || !line.get(2).equals(baseSha))
            return "HEAD 不是「原 PR commit＋基準 commit」的合併 commit（上層 commit：" + String.join(" ", line.subList(1, line.size())) + "）";
        for (String path : conflicts) {
            // git grep 找不到時結束碼為 1。
            String markers = gitOutput(ws, true, "--literal-pathspecs", "grep", "-n", "-E", "^(<<<<<<<|>>>>>>>)( |$)|^=======$", "HEAD", "--", path);
            if (!markers.isBlank()) return "衝突檔仍有衝突標記：" + path;
        }
        String auto = autoMergeTree(ws, parentHead, baseSha);
        List<String> extra = gitOutput(ws, "-c", "core.quotePath=false", "diff", "--name-only", "--no-renames", auto, "HEAD")
                .lines().filter(s -> !s.isBlank() && !conflicts.contains(s)).toList();
        if (!extra.isEmpty()) return "衝突檔以外的檔案與自動合併結果不同：" + String.join("、", extra.stream().limit(20).toList());
        return null;
    }

    /** 工作區是否存在且是 git repository。 */
    public boolean exists(String taskId) {
        return Files.isDirectory(pathFor(taskId).resolve(".git"));
    }
}
