# Release 流程（Phase 6E）

> 适用基线：main a03606b。路线依据：[Phase5D→Release 1.0 收尾方案](../Minecraft-QUIC-Phase5D-to-Release-1.0.md) §7（Phase 6E）与 §10（Release 1.0.0）。若本文件与路线图冲突，以路线图为准并同步修改本文件。
>
> **验证状态（不得删除）**：本分支新增的 workflow 与脚本**尚未在 GitHub Actions 上实际运行过**，也没有创建或推送任何 tag、没有创建 GitHub Release。本地已验证的内容见 §9；Windows/Linux GitHub-hosted runner 上的依赖解析、完整测试、artifact 上传、tag 触发以及 `gh release` 发布路径均**尚未验证**。不要把 workflow 文件存在或本地脚本通过当作 Actions 已通过的证据。

## 1. 当前事实（以 Gradle 配置为准）

- [build.gradle](../../build.gradle)：`version = mod_version`、`base { archivesName = mod_id }`、Java 21 toolchain（`java.toolchain.languageVersion = JavaLanguageVersion.of(21)`）、`tasks.named('test', Test) { useJUnitPlatform() }`。
- [gradle.properties](../../gradle.properties)：当前 `mod_id=lsf_quic`、`mod_version=0.1.0-alpha.1`（a03606b）。
- 由此当前 JAR 路径是 `build/libs/lsf_quic-0.1.0-alpha.1.jar`；把 `mod_version` 升到 `1.0.0` 并提交后是 `build/libs/lsf_quic-1.0.0.jar`。版本变化时两者同时变化；不要写死版本、大小或哈希。
- 测试结果：JUnit XML 位于 `build/test-results/test/TEST-*.xml`；HTML 报告位于 `build/reports/tests/test/`。
- Gradle wrapper：9.8.1，声明在 `gradle/wrapper/gradle-wrapper.properties`；wrapper JAR 已提交。本分支给 `gradlew` 补了可执行位（从 100644 改为 100755），Linux 全新 checkout 可直接 `./gradlew`。
- **当前 a03606b 根目录没有 `LICENSE` 与 `CHANGELOG.md`**（只有 `README.md`、`THIRD_PARTY_NOTICES.md`）。Release 预检会因此失败，这是路线图 §10.1/§10.3 要求的发布前置；正式 1.0.0 tag 前必须补齐，workflow 不会伪造这两个文件。
- 当前 `mod_version` 仍是 `0.1.0-alpha.1`：若现在打 `v1.0.0` tag，预检会因 tag 与 `mod_version` 不一致失败；必须先提升版本并提交，再打 tag。

## 2. 文件一览

| 文件 | 作用 |
|---|---|
| [.github/workflows/ci.yml](../../.github/workflows/ci.yml) | push / PR / 手动触发的 Windows + Linux CI：clean build、JUnit、JAR、SHA-256、artifact 与测试结果归档 |
| [.github/workflows/release.yml](../../.github/workflows/release.yml) | 仅 `v*` tag push 触发：预检 → 从 tag clean build → 生成发布包 → 发布 GitHub Release |
| [scripts/ci/collect-artifacts.ps1](../../scripts/ci/collect-artifacts.ps1) | CI 构建后校验 JUnit/JAR，生成 `build/ci-artifacts/`（JAR、`checksums.txt`、`test-summary.txt`） |
| [scripts/release.ps1](../../scripts/release.ps1) | tag 预检（`-PreflightOnly`）与本地/CI 共用的发布包装配（`release/`） |
| 本文件 | 发布流程、命令、前置条件、未验证项 |

两个脚本都要求 PowerShell 7+（`pwsh`），在 Windows 与 Linux 上使用同一份逻辑；GitHub-hosted 的 ubuntu-latest / windows-latest 预装 `pwsh`。脚本只读 Git 历史与构建输出，**从不创建、移动或推送 tag**。

## 3. CI 工作流（`ci.yml`）

触发：

- `push`：任意分支或 tag 的 push（没有 branches 过滤）；
- `pull_request`：任意 PR 事件；
- `workflow_dispatch`：手动。

权限仅为 `contents: read`（`persist-credentials: false`）。并发组为 `ci-<workflow>-<PR 号或 ref>`；只有 pull_request 事件会 `cancel-in-progress`，main 等分支的 push 不会被后一次运行取消。

矩阵（`fail-fast: false`，单个 job `timeout-minutes: 60`）：

| name | runs-on |
|---|---|
| Linux | `ubuntu-latest` |
| Windows | `windows-latest` |

每个 job 的步骤：

1. `actions/checkout`（commit SHA 固定，见 workflow 内注释与 §9）。
2. `actions/setup-java`，Temurin **Java 21**。
3. 打印 HEAD / Java / Gradle 版本；确认 checkout 后的工作区干净（若 `git status --porcelain` 非空则失败）；并断言 checkout 中不存在 `.research/local-maven` 与 `build/`（clean-room 起点）。
4. clean build + 全量测试（命令与 §6 相同，另加 `--stacktrace`）：
   - Linux：`./gradlew clean build --no-build-cache --no-daemon --console=plain --stacktrace`
   - Windows：`.\gradlew.bat clean build --no-build-cache --no-daemon --console=plain --stacktrace`
5. 校验 build 副作用：测试会重写跟踪的 `docs/evidence/spill-*.log`（见 §4.2 第 5 步）；workflow 只允许 `^ M docs/evidence/` 的改动，否则失败；随后执行 `git restore --worktree -- docs/evidence` 并断言工作区重新干净。
6. 运行 `scripts/ci/collect-artifacts.ps1`（仅成功时）：
   - 读取 `gradle.properties` 的 `mod_id`/`mod_version`，找到 `build/libs/<mod_id>-<mod_version>.jar`；
   - 解析全部 `TEST-*.xml`：要求 ≥1 个测试且 `failures=0`、`errors=0`（否则脚本报错；Gradle 自身也会让 build 失败）；
   - 确认 JAR 是有效 ZIP 且含 `META-INF/MANIFEST.MF` 与 `META-INF/neoforge.mods.toml`；
   - 生成小写 64 位 SHA-256，重写 `build/ci-artifacts/`，写入 JAR 副本、`checksums.txt`、`test-summary.txt`，并追加 job step summary。
7. 上传 artifact（`actions/upload-artifact`，v4 起不可覆盖同名 artifact）。

Artifact（保留 14 天）：

| Artifact 名 | 内容 |
|---|---|
| `lsf-quic-ci-Linux` / `lsf-quic-ci-Windows` | `lsf_quic-<mod_version>.jar`、`checksums.txt`、`test-summary.txt`；仅在构建与收集成功时上传（`if-no-files-found: error`） |
| `lsf-quic-test-results-Linux` / `lsf-quic-test-results-Windows` | `build/test-results/test/`（JUnit XML）、`build/reports/tests/test/`（HTML）、`build/ci-artifacts/test-summary.txt`；`if: always()`，失败时也尽量归档；无文件时 warn 而不掩盖原始失败 |

`checksums.txt` 为 GNU `sha256sum` 兼容格式：`<64 位小写十六进制><两个空格><文件名><LF>`。在下载目录可 `sha256sum -c checksums.txt`（Linux）校验。

> 仅推 tag 时，`ci.yml` 与 `release.yml` 都会分别运行：CI 负责两平台常规验证，Release 负责 §4 的发布门禁；发布是否成功只看 Release workflow 的 build/publish job。

## 4. Release 工作流（`release.yml`）

触发：**仅** tag push，filter 为 `v*`。不挂 `workflow_dispatch`，也不因 branch push 触发。workflow 顶层权限 `contents: read`；只有 `publish` job 单独提升为 `contents: write`（`build` job 不持有写权限）。并发组 `release-<tag>`，`cancel-in-progress: false`。

### 4.1 Job 1：`preflight`（`ubuntu-latest`，10 分钟）

checkout 触发 tag（`ref: github.ref`，`fetch-depth: 0`，`persist-credentials: false`）后执行：

```powershell
./scripts/release.ps1 -Tag $env:TAG -PreflightOnly
```

脚本依次要求：

1. 运行来自真实 tag push（`GITHUB_REF_TYPE=tag`）；tag 名匹配 `^vMAJOR.MINOR.PATCH(-prerelease)?$`；
2. tag 名**必须等于** `v<mod_version>`（`gradle.properties`）；例如 `mod_version=1.0.0` ↔ tag `v1.0.0`；
3. tag 必须存在于本地且是 **annotated tag**（`git cat-file -t` 为 `tag`；轻量 tag 拒绝）；
4. tag 解引用到的 commit **必须等于当前 HEAD**（checkout 在 tag 指向的 commit 上）；
5. 工作区干净：`git status --porcelain=v1 --untracked-files=all` 必须为空（含未跟踪非忽略文件）；
6. 根目录 `README.md`、`CHANGELOG.md`、`LICENSE`、`THIRD_PARTY_NOTICES.md` 均存在且非空。

preflight 的 run block 还会断言 checkout 中不存在 `.research/local-maven` 或 `build/`（release build 必须从 clean-room 起点开始）。

这里**不验证**人工审查是否完成、tag 是否位于 main 历史、签名是否可信——这些由发布清单/人工流程负责（§7）。

### 4.2 Job 2：`build`（`ubuntu-latest`，60 分钟；`needs: preflight`）

1. 再次 checkout 同一个 tag（`fetch-depth: 0`）；
2. setup Java 21（Temurin），打印 Java/Gradle 版本；
3. 再跑一次 `release.ps1 -PreflightOnly`（防止 checkout 与预检之间状态变化）；
4. 从 tag commit 执行 **clean build + 全量测试**：`./gradlew clean build --no-build-cache --no-daemon --console=plain --stacktrace`；
5. 校验 build 副作用并恢复 evidence 日志：`Phase4ASpillAcceptanceTest` 每次运行都会重写跟踪文件 `docs/evidence/spill-load-test.log`、`spill-multiplayer-test.log`、`spill-long-running-test.log`。workflow 先检查 `git status --porcelain` 只包含 `^ M docs/evidence/` 的条目（出现任何其它改动立即失败，不用清理掩盖），再执行 `git restore --worktree -- docs/evidence` 并断言 `git status --porcelain` 为空；之后 stage 里的 `release.ps1` 会再次确认工作区干净；
6. 运行 `./scripts/release.ps1 -Tag $env:TAG`（无 `-PreflightOnly`）：重新执行上述全部预检，再校验 JUnit XML（≥1 测试、0 failures、0 errors）与 JAR，重新生成 `release/`（先删除旧目录，避免残留）；
7. 上传 `lsf-quic-release-<version>` artifact（`release/` 整个目录，保留 90 天）；
8. `if: always()` 上传 `lsf-quic-release-test-results`（JUnit XML + HTML，保留 90 天）。

**发布用的 JAR 只来自 Ubuntu runner 上从 tag commit 的 clean build**；Windows runner 的 CI 产物只用于验证，不用于发布。发布目录 `release/` 包含 8 个文件：

| 文件 | 来源/说明 |
|---|---|
| `<mod_id>-<mod_version>.jar` | 从 `build/libs/` 复制的唯一发布二进制；`checksums.txt` 覆盖它 |
| `checksums.txt` | `<sha256><两个空格><jar 文件名><LF>`，GNU `sha256sum -c` 兼容 |
| `README.md`、`CHANGELOG.md`、`LICENSE`、`THIRD_PARTY_NOTICES.md` | 从 tag commit 根目录原样复制（必须存在且非空） |
| `release-notes.md` | 自动生成的 Release Notes（见下） |
| `release-manifest.json` | 溯源清单（见下） |

`release-notes.md`（自动生成）：标题与 tag、完整 commit SHA、commit 日期、JAR 名/字节数、SHA-256、测试计数；随后原样嵌入 **annotated tag message**（让维护者写发布声明）；再列出上一个被 `git describe --tags --match 'v*'` 找到的 `v*` tag 到该 commit 的非 merge commit（没有旧 tag 时列出该 tag 可达的全部非 merge commit）；最后是构建命令、Java 21、JUnit 计数与校验提示。**发布说明必须公开的支持范围等内容由 tag message 承载**（见 §7.2 的检查清单）；脚本不会编造支持声明。

`release-manifest.json` 字段：`schema`、`tag`、`version`、`commit`、`commit_subject`、`commit_date`、`tag_object`、`tagged_at`、`generated_at`、`jar { file, bytes, sha256 }`、`tests { suites, tests, failures, errors, skipped, junit_xml_files }`、`build_command`；在 GitHub Actions 中还会附带 `github { repository, workflow, run_id, run_attempt, ref, sha }`。

### 4.3 Job 3：`publish`（`ubuntu-latest`，15 分钟；`needs: [preflight, build]`）

权限：`contents: write`；使用内置 `github.token`（`GH_TOKEN`），不需要 PAT。步骤：

1. `actions/download-artifact` 下载 `lsf-quic-release-<version>` 到 `release/`；
2. 校验恰好存在 8 个预期文件（无多余文件），并执行 `( cd release && sha256sum -c checksums.txt )`；校验失败不发布；
3. 若 `gh release view "$TAG"` 成功（已存在该 tag 的 release，含 draft）→ 立即失败，**绝不修改/覆盖已有 release**；
4. `gh release create "$TAG" --verify-tag --draft ... --notes-file release/release-notes.md`（prerelease 版本自动加 `--prerelease`）。**必须带 `--verify-tag`**：若 tag 不存在，`gh` 会报错而不会代建 tag；
5. `gh release upload` 上传 7 个资产：JAR、`checksums.txt`、`README.md`、`CHANGELOG.md`、`LICENSE`、`THIRD_PARTY_NOTICES.md`、`release-manifest.json`（`release-notes.md` 作为 Release body，不重复上传为资产）；
6. `gh release edit "$TAG" --draft=false` 正式发布（先完成全部上传再公开，避免半成品对外）；最后打印 `gh release view ... --json ...` 核对。

**不可变性与失败语义**：

- workflow 从不创建、移动、强推 tag；不删除或编辑已存在的 release/资产；重复运行遇到已发布 release 直接失败。
- 若在 `publish` 中途失败留下 draft：先人工确认后**手动**在 GitHub 删除该 draft，再处理重跑；不要为了重跑而移动 tag。
- 发布后若发现缺陷：不要重用/覆盖该 tag 或资产；按版本策略发布新的 patch tag（例如 `v1.0.1`）。
- 要获得 GitHub 层面的强制不可变，仍需在仓库设置中启用 **Immutable releases**（若当前 GitHub 套餐/界面提供）并用 tag ruleset/保护规则限制 `v*` tag 的移动与删除；workflow 自身只保证不主动覆写。

## 5. 版本、tag 与当前缺口

- tag 规则：`v<mod_version>`，`mod_version` 来自 `gradle.properties`；只接受 annotated tag（`git tag -a`）。可用预发布后缀：`v1.0.0-rc.1` 对应 `mod_version=1.0.0-rc.1`（脚本会传 `--prerelease`）。
- tag → commit → 构建：preflight 要求 `git rev-parse <tag>^{commit} == git rev-parse HEAD`；build job 再 checkout 同一 tag。manifest 记录 commit、tag object 与 tag 时间。
- 当前缺口（a03606b）：缺 `LICENSE`、`CHANGELOG.md`；`mod_version` 尚未提升到 `1.0.0`。在补齐并提升版本前，Release 预检必然失败；这是有意的门禁，不是脚本故障。

## 6. 本地命令

以下命令在仓库根目录执行。版本、JAR 路径以实际 `gradle.properties` / `build.gradle` 为准。本地脚本需要 `pwsh`（PowerShell 7+）。

### 6.1 Java 21 与 clean build

Windows PowerShell：

```powershell
$env:JAVA_HOME = 'D:\lsfdc\IDE\jdk-21'   # 任意 JDK 21
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
java -version
.\gradlew.bat clean build --no-build-cache --no-daemon --console=plain
```

Linux / macOS / Git Bash：

```bash
export JAVA_HOME=/path/to/jdk-21
export PATH="$JAVA_HOME/bin:$PATH"
java -version
./gradlew clean build --no-build-cache --no-daemon --console=plain
```

只跑测试可把 `clean build` 换成 `cleanTest test`（例如 `.\gradlew.bat cleanTest test --no-build-cache --no-daemon --console=plain`）。

### 6.2 查看 JAR 与 SHA-256

Windows：

```powershell
$version = ((Select-String -Path gradle.properties -Pattern '^mod_version=').Line -split '=', 2)[1].Trim()
$jar = "build\libs\lsf_quic-$version.jar"
Get-Item -LiteralPath $jar | Select-Object Name, Length
(Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash.ToLowerInvariant()
```

Linux：

```bash
version="$(sed -n 's/^mod_version=//p' gradle.properties)"
ls -l "build/libs/lsf_quic-${version}.jar"
sha256sum "build/libs/lsf_quic-${version}.jar"
```

注意 `Get-FileHash` 默认输出大写；`checksums.txt` 与 step summary 使用小写。

### 6.3 本地演练发布预检与装配（可选，不替代 Actions）

在已通过审查、准备发布的 tag 上（tag 已存在且 checkout 到 tag）：

```powershell
# 1) 预检（不要求已有构建产物）
pwsh -NoProfile -File .\scripts\release.ps1 -Tag v1.0.0 -PreflightOnly
# 2) 从 tag clean build 并跑全量测试
.\gradlew.bat clean build --no-build-cache --no-daemon --console=plain
# 2b) Phase4ASpillAcceptanceTest 会重写 docs/evidence/spill-*.log；确认只改了这些文件后恢复
git status --short
git restore --worktree -- docs/evidence
# 3) 校验构建输出并装配 release/（会重新做预检）
pwsh -NoProfile -File .\scripts\release.ps1 -Tag v1.0.0
Get-Content .\release\checksums.txt
Get-ChildItem .\release | Select-Object Name, Length
```

Linux 把构建命令换成 `./gradlew clean build --no-build-cache --no-daemon --console=plain`，脚本命令换成 `pwsh -NoProfile -File ./scripts/release.ps1 -Tag v1.0.0 -PreflightOnly` / `... -Tag v1.0.0`；校验 checksum：`(cd release && sha256sum -c checksums.txt)`。

- `release/` 是生成目录，已加入 `.gitignore`，不要提交；脚本每次先删除再重建。
- **已知测试副作用**：`Phase4ASpillAcceptanceTest` 每次运行都会重写 `docs/evidence/spill-load-test.log`、`spill-multiplayer-test.log`、`spill-long-running-test.log`。本地在 clean build 后按上面第 2b 步先确认 `git status --short` 只列出这些文件，再 `git restore --worktree -- docs/evidence`；否则 `release.ps1` 会因工作区不干净拒绝装配。workflow 在 build 与 stage 之间也有对应步骤：只允许 `docs/evidence/` 的改动，其它任何跟踪文件改动都会直接失败。
- 本地脚本会重新检查 tag、HEAD、干净工作区与必需文档，并在 JUnit 有失败或 JAR 异常时拒绝装配。
- **本机环境警告**：本机直接联网解析 NeoForge 构件失败（见 §8.2）。开发机上若存在被忽略的 `.research/local-maven`，需先复制/junction 到 worktree 的 `.research/local-maven` 并加 `--offline` 才能构建；脚本检测到该目录会打印警告。这样产出的 `release/` 只用于本地演练，**正式发布以 GitHub Actions 的全新 runner 构建为准**。

## 7. 正式发布 Runbook（1.0.0）

### 7.1 前置

- [ ] 路线图 §9 的 RC 审查、§10.1 的发布前检查全部完成（含独立审查 Blocker/High = 0、部署文档、兼容矩阵等）。
- [ ] 根目录 `LICENSE`、`CHANGELOG.md`、`README.md`、`THIRD_PARTY_NOTICES.md` 完整；`mod_version` 已改为目标版本（如 `1.0.0`）并合入受审 commit。
- [ ] 本地 `clean build` 通过（记录测试计数、JAR 大小、SHA-256），并已确认 `git status` 干净。
- [ ] 仓库设置：Actions 启用；允许 workflow 的 `GITHUB_TOKEN` 获得 `contents: write`（publish job 已显式声明；组织/仓库策略不得把它限制成只读）；强烈建议启用 Immutable releases 并保护 `v*` tag。
- [ ] 确认 Windows + Linux CI 在此 commit 上通过（首次合入 workflow 后先观察至少一轮真实 Actions 结果）。

### 7.2 手工创建并推送 tag（唯一创建 tag 的步骤；批准后执行）

以下命令**本分支没有执行**（未创建/未推送任何 tag）：

```powershell
git switch main
git pull --ff-only
git status --short
git rev-parse HEAD                           # 记下受审 commit
git tag -a v1.0.0 -m "<完整的发布说明，见下>"
git push origin v1.0.0                       # 触发 Release workflow
```

tag message 会被生成进 `release-notes.md` 并作为 GitHub Release 正文的一部分。路线图 §10.3 要求发布说明公开：支持的 Minecraft 版本、NeoForge 版本、Java 版本、服务端实现与版本、TCP fallback 行为、Pin 配置说明、地址投影默认值与限制、已知不支持项、性能测试条件与结果、兼容性矩阵。**请在 tag message 中真实、完整地写出这些内容**（脚本会自动追加 SHA-256、测试计数与 commit 信息）。若已有 tag，按路线图先核对指向，不覆盖、不强移。

### 7.3 发布后核对

- GitHub Actions 页面：`preflight` → `build` → `publish` 均成功；日志中的 `Release bundle staged`、`SHA-256`、测试计数与 artifact 保留情况。
- `gh release view v1.0.0 --json url,isDraft,isPrerelease,assets`：非 draft，资产为 7 个（JAR、`checksums.txt`、`README.md`、`CHANGELOG.md`、`LICENSE`、`THIRD_PARTY_NOTICES.md`、`release-manifest.json`），正文为 `release-notes.md`。
- 下载资产后重新校验：`sha256sum -c checksums.txt`（或 Windows `Get-FileHash` 与 `checksums.txt` 对比）；核对 `release-manifest.json` 的 `commit` 与 `git rev-list -n 1 v1.0.0` 一致。
- 记录 JAR 大小、SHA-256、测试计数与 Actions run URL 到发布记录。**在首次真实 Actions run 成功并完成上述核对前，不得宣称 Phase 6E 验收通过。**

## 8. 环境前提、网络与缓存

### 8.1 GitHub-hosted runner 的 clean 前提

- 每次 job 都是全新 runner：没有本地 `build/`、`.gradle/`、用户 Gradle 缓存；checkout 不包含被 `.gitignore` 忽略的 `.research/local-maven`。workflow 不配置 `actions/cache`，也不调用 `--offline`、不复制本地镜像；`--no-build-cache` 禁用 Gradle build cache，`clean` 清除 `build/`，`--no-daemon` 不留 daemon。因此构建不依赖开发机残留构建缓存或未提交文件（依赖下载缓存除外，见下）。CI 与 Release 的 preflight run block 也会显式拒绝 checkout 中出现的 `.research/local-maven` 或 `build/`。
- wrapper 自身：`gradle-wrapper.jar` 已提交；Gradle 9.8.1 发行包从 `services.gradle.org` 下载（`distributionUrl`）。
- 插件：`settings.gradle` 的 `pluginManagement` 先读已提交的 `gradle/local-repo`（ModDevGradle 2.0.148 插件本体）；其传递依赖（如 `gradle-idea-ext`）以及其余插件/依赖仍需从上游仓库解析。
- 依赖仓库（以 `settings.gradle` / `build.gradle` 为准）：`bmclapi2.bangbang93.com/maven/`（可能重定向到 `mirrors.cernet.edu.cn`）、`maven.aliyun.com`、Maven Central、`maven.neoforged.net/releases`、`maven.neoforged.net/mojang-meta`、`libraries.minecraft.net`、Gradle Plugin Portal 等。ModDevGradle 的 `createMinecraftArtifacts` 还会下载/处理 Minecraft 与 NeoForge 构件。**首次运行会冷下载依赖，耗时可能明显长于本地，且必须能访问上述上游。**
- Java：setup-java 安装 Temurin 21；build.gradle 的 toolchain 也要求 21。

### 8.2 本机受限网络与 `.research/local-maven`（不是 CI 依赖）

本机（a03606b 环境）直接对 worktree 执行 clean build 时，`:createMinecraftArtifacts` 解析 `net.neoforged:AutoRenamingTool:2.0.17` 失败：`bmclapi2` 重定向到的 `mirrors.cernet.edu.cn` SSL 握手被中断。项目既有做法是：把主工作区被忽略的 `.research/local-maven` 复制（或 junction）到本 worktree 的 `.research/local-maven`，并加 `--offline` 构建（`settings.gradle` 仅在该目录存在时把它加入仓库）。该目录约数百 MB，属于本机缓存、不在提交中。因此：

- CI/release workflow **不会**读取或提交 `.research/local-maven`，也没有 `--offline`；它们依赖 GitHub-hosted runner 能访问上游。**这一前提尚未在真实 Actions 上验证**，首次运行若卡在依赖解析/Socket 错误，应视为环境网络问题排查，而不是跳过测试或提交本地镜像。
- 若必须使用自托管/受限网络 runner：需为其提供可达的上游网络或受控只读缓存/镜像；不要提交机器缓存。任何对 `settings.gradle`/仓库地址的修改都需走代码审查与单独验证。
- 本地按 `6.3` 演练时，使用本地镜像生成的 `release/` 不能当作正式发布物；正式发布只能在 tag 触发的 Release workflow 中产生。

## 9. 已做验证与未验证项（截至本分支最后一次本地检查）

已执行（本机 Windows + JDK 21.0.11 + Gradle wrapper 9.8.1）：

- `actionlint` v1.7.12（带 ShellCheck 0.12.0）校验 `.github/workflows/ci.yml` 与 `release.yml`，0 问题；另用 Node `yaml` 解析器检查 YAML 语法与结构（CI 1 job / 9 steps；Release 3 jobs：preflight、build、publish）。两个 PowerShell 脚本通过 PowerShell AST 语法解析。
- 在 worktree 中（为绕开本机上游不可达，按 §8.2 使用只读本地镜像并加 `--offline`）执行 `gradlew clean build --no-build-cache --no-daemon --console=plain`：BUILD SUCCESSFUL；320 tests / 61 suites / 0 failures / 0 errors / 0 skipped（61 个 `TEST-*.xml`）；JAR `lsf_quic-0.1.0-alpha.1.jar` 9,845,491 bytes、SHA-256 `07F6BAAB…03C6C25`（与基线一致）。之后又执行 `gradlew cleanTest test --no-build-cache --no-daemon --console=plain --offline`：同样 320/61/0/0/0。新增的文档/脚本/YAML 不改动生产代码或 README；**这些是本机 Windows 结果，不等同于 Linux 或 GitHub-hosted runner 上通过**。
- 用 worktree 的构建输出运行 `scripts/ci/collect-artifacts.ps1`：校验 JUnit（61 suites/320 tests/0/0/0）与 JAR，生成 `build/ci-artifacts/`；`checksums.txt` 的 SHA-256 与 `Get-FileHash` 及 Git Bash `sha256sum -c` 一致；`GITHUB_OUTPUT` 与 `GITHUB_STEP_SUMMARY` 的写入格式本地验证通过。
- 构建副作用：`Phase4ASpillAcceptanceTest` 会重写 `docs/evidence/spill-load-test.log`、`spill-long-running-test.log`、`spill-multiplayer-test.log`。提交后工作区只剩这些测试重写时，workflow 的受限清理片段（只允许 `^ M docs/evidence/`，再 `git restore --worktree -- docs/evidence`）验证通过并恢复干净；额外加入其它未跟踪文件时该片段按设计 exit 1。最终提交不包含 evidence 日志改动。
- `scripts/release.ps1`：负例（非法 tag、版本不匹配、tag 不存在、dirty working tree、JUnit failures=1、轻量 tag）均以非 0 退出拒绝。在临时隔离 git 仓库（非本仓库、未推送；仅临时仓库内有合成 annotated tag、临时 `LICENSE`/`CHANGELOG.md` 和复制的测试 JAR/JUnit 输出）运行 `-PreflightOnly` 与 stage：生成 8 个文件；`checksums.txt` 经 Git Bash `sha256sum -c` 通过；`release-manifest.json` 的 commit/SHA/tests 与临时仓库一致；`release-notes.md` 含 tag message、commit、SHA-256、测试计数、变更列表与 previous `v*` tag 区间。**本仓库内没有创建任何 tag，没有 push，也没有调用 `gh release`。**

未验证（必须在首次真实运行中确认）：

- GitHub Actions 从未运行：workflow 语法正确不等于能跑通；Windows/Linux runner 的实际依赖解析、`createMinecraftArtifacts`、全部测试是否通过、耗时与失败重试均未知；Linux 上测试是否全部稳定未知。
- `actions/checkout@v7.0.1`（commit `3d3c42e…`）等 action 的 SHA 固定只做了静态核对；未验证未来 runner 兼容性。workflow 用到的 `pwsh`、`gh`、`sha256sum` 在 GitHub-hosted 镜像上的可用性按惯例假定，尚未实跑。
- Release workflow 的 `preflight`、`build`、`publish` 全链路，`gh release create --draft/upload/edit`、`--verify-tag`、`--prerelease`，GitHub Release 页面/资产/不可变设置均未实际执行。
- `tag push` 触发、`ci.yml` 在 tag push 同时运行、artifact 名称/下载路径、`GITHUB_OUTPUT` 输出与 `GITHUB_STEP_SUMMARY` 在真实 Actions 中的表现未验证。
- 当前仓库缺 `LICENSE` / `CHANGELOG.md` 且 `mod_version` 非 `1.0.0`：在补齐前 Release 预检按设计会失败；这是已知缺口，不是已验证可发布状态。

## 10. 维护

- 修改 `gradle.properties` 的 `mod_id`/`mod_version` 或 `build.gradle` 的 artifact 命名后，同步检查两个脚本与 §6 的路径示例；脚本会从 `gradle.properties` 推导 `<mod_id>-<mod_version>.jar`。
- 升级 action：同时更新 `uses` 的 40 位 commit SHA、行尾 `# vX.Y.Z` 注释及本文件；重新运行 `actionlint`。
- 修改发布资产集合/顺序时同时更新 `release.ps1` 的 `release/` 生成、`release.yml` 的校验清单与上传清单、以及 §4 的表格。
