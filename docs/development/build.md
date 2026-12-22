# 构建与本地验证

> 适用基线：`main` `a03606b`；Minecraft 1.21.1 · NeoForge 21.1.264 · Java 21 · 模组 `0.1.0-alpha.1`。
> CI / 自动发布与正式 release 步骤由 Phase 6E 的 [release-process.md](release-process.md) 维护；本文是本地构建、测试与开发运行的权威操作说明。配置字段见 [configuration.md](../deployment/configuration.md)。

## 1. 环境要求

| 项目 | 要求 / 基线事实 |
|---|---|
| JDK | **Java 21**。`build.gradle` 的 Java toolchain 为 21，`options.release = 21`；需要 `JAVA_HOME` 指向 JDK 21（示例：`D:\lsfdc\IDE\jdk-21`，只是开发机路径，可换成任意 JDK 21） |
| Gradle | 使用仓库自带 wrapper **9.8.1**（`gradle/wrapper/gradle-wrapper.properties`）。不要依赖系统安装的其它 Gradle 版本 |
| 构建插件 | ModDevGradle **2.0.148**，从仓库内 `gradle/local-repo` 解析（为了不等待被阻断的上游） |
| 游戏 / 加载器 | Minecraft 1.21.1 / NeoForge 21.1.264（`gradle.properties` 的 `minecraft_version` / `neo_version`） |
| 网络 | 首次构建需下载 Gradle 发行版及依赖（`settings.gradle` 配了多组镜像 / 仓库）。受限网络下的本地镜像见 §5 |
| 已验证平台 | 仓库记录的基线在 **Windows 11**（PowerShell / `gradlew.bat`）上执行；Linux / macOS 本地构建未在本基线验证留档（跨平台 CI 见 release-process.md，Actions 尚未在 GitHub 实际运行） |
| 运行库 | JAR 内已通过 Jar-in-Jar 打包 Kwik 0.12.5、agent15 4.0、HKDF 2.0.0、SipHash 2.0.1、BouncyCastle 1.78.1 三件套（见 [../../THIRD_PARTY_NOTICES.md](../../THIRD_PARTY_NOTICES.md)）；无需手工下载 |

`gradle.properties` 另外设置了 `org.gradle.jvmargs=-Xmx3G -Dfile.encoding=UTF-8`、`org.gradle.daemon=false`、`org.gradle.parallel=false`、`org.gradle.caching=true`。仓库的正式 clean build 记录使用 `--no-build-cache --no-daemon --console=plain`，避免把缓存命中当作重新验证。

## 2. 干净构建（推荐命令）

在仓库或 worktree 的根目录（不是主工作区时也一样）：

```powershell
$env:JAVA_HOME = '<JDK21 安装目录>'          # 如 D:\lsfdc\IDE\jdk-21
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
Set-Location <repo-or-worktree>

.\gradlew.bat clean build --no-build-cache --no-daemon --console=plain
```

Linux / macOS（若 `gradlew` 有可执行位；见 §6）：

```bash
export JAVA_HOME=<JDK21 安装目录>
export PATH="$JAVA_HOME/bin:$PATH"
cd <repo-or-worktree>
./gradlew clean build --no-build-cache --no-daemon --console=plain
```

预期结果：

- 控制台出现 `BUILD SUCCESSFUL`；完整 clean `build` 包含 `compileJava`、`jarJar`、`jar`、`test`、`check`。
- 产物路径跟随 `base.archivesName = mod_id` 与 `version = mod_version`：当前为 **`build/libs/lsf_quic-0.1.0-alpha.1.jar`**；不要假设未来版本的文件名不变。
- 检查大小与哈希（PowerShell）：

  ```powershell
  Get-ChildItem .\build\libs
  Get-Item .\build\libs\lsf_quic-0.1.0-alpha.1.jar | Select-Object Name, Length
  Get-FileHash .\build\libs\lsf_quic-0.1.0-alpha.1.jar -Algorithm SHA256
  ```

- 可选的 JAR 内容抽查：`jar tf build/libs/lsf_quic-0.1.0-alpha.1.jar` 应含 `META-INF/neoforge.mods.toml`、`META-INF/jarjar/metadata.json`、`lsf_quic.mixins.json` 及 7 个嵌套库。
- 仓库最近记录的 clean build（代码相同的 `51820bd` 基线；`a03606b` 只在其上新增路线图文档）：**320 tests / 61 suites / 0 failures / 0 errors / 0 skipped**，JAR 9,845,491 bytes，SHA-256 `07F6BAABD2A0B63BBDF408CF1464B3647A291831276B5DD10657C64BE03C6C25`。这是历史验证值，不是对每次新构建的承诺；新构建的实际 size / hash 必须自己记录。[README](../../README.md) 与 [../testing-phase4-final.md](../testing-phase4-final.md) 有来源。

> 当前 `a03606b` 还没有 `LICENSE` / `CHANGELOG.md`，也没有正式 Release；本地 `build` 的成功不等于可发布。正式发布前置条件与自动化以 [release-process.md](release-process.md) 为准。

## 3. 测试

```powershell
# 全量测试（JUnit 5 / JUnit Platform）
.\gradlew.bat test --console=plain

# 强制真正执行（不复用 up-to-date / build cache）
.\gradlew.bat cleanTest test --no-build-cache --console=plain

# 只跑相关测试类 / 包（示例）
.\gradlew.bat test --tests "top.lsfstudio.quic.transport.PinRotationPolicyTest"
.\gradlew.bat test --tests "top.lsfstudio.quic.transport.*" --tests "top.lsfstudio.quic.connection.*"
```

- 结果查看：`build/test-results/test/TEST-*.xml` 与 HTML 报告 `build/reports/tests/test/index.html`。汇总测试数量时以 XML 为准（README 中的 320 tests / 61 suites 即来自这些 XML）。
- 测试是 JVM 内单元 / 集成测试：包含真实 Kwik loopback UDP、真实 `MultiStreamRelay`、loopback TCP socket 对与真实 `Connection` 类，但**不启动 Minecraft 进程，不占用 25565**。部分测试会绑定 127.0.0.1 的临时 UDP 端口；需要本机 loopback 正常。
- **测试副作用**：`Phase4ASpillAcceptanceTest` 会重写被跟踪的证据文件 `docs/evidence/spill-*.log`；全量测试后如果这些文件出现在 `git status`，恢复它们（`git checkout -- docs/evidence`）再提交，除非任务就是要更新证据。测试加载日志实现可能在根目录生成 `logs/`（已忽略）。
- 测试耗时在开发机上是分钟级（历史记录全量测试约 1–2 分钟，随机器变化）；如需截取某个失败类的细节，先单独重跑该类排除与其它测试的相互影响。
- 已知环境型偶发：Windows 文件句柄可能导致 spill 临时目录删除相关测试偶发失败（`另一个程序正在使用此文件`）；记录见 [../testing-phase4d-lifecycle.md](../testing-phase4d-lifecycle.md)。不要因此直接判定生产代码回归；先单独重跑对应测试。

## 4. 可选：开发运行（run* 任务）

`build.gradle` 定义了 NeoForge ModDevGradle 运行：

- `runClient`：dev 客户端；
- `runServer`：dev dedicated server，带 `--nogui`；
- `runClientJoinTest`：带 `--quickPlayMultiplayer 127.0.0.1:25570` 的 dev 客户端，仅用于连接本机隔离测试服。

```powershell
.\gradlew.bat runServer --no-daemon --console=plain
.\gradlew.bat runClient --no-daemon --console=plain
.\gradlew.bat runClientJoinTest --no-daemon --console=plain
```

注意：

- `run/` 是开发运行目录（已忽略，不在版本控制）。你需要自己的 `eula.txt`、`server.properties`；仓库历史测试配置使用 `server-port=25570` 与 `online-mode=false`，**不要指向正式 25565**，也不要在 25565 上跑 dev 服务端。启动前核对端口空闲。
- 若要验证默认 raw / packet-aware / 多流，按 [../deployment/configuration.md](../deployment/configuration.md) 与 [../deployment/client-installation.md](../deployment/client-installation.md) / [server-installation.md](../deployment/server-installation.md) 修改 **`run/config/lsf_quic-common.toml`** 并重启两端；日志确认监听与 ALPN。证据记录见 [../testing.md](../testing.md)。
- 首次 dev 运行若遇 `NoClassDefFoundError: org/bouncycastle/...`：`build.gradle` 已把 Jar-in-Jar 库通过 `additionalRuntimeClasspath` 暴露给 dev run（NeoForge 1.21.8 及以下的已知行为），不要删这行。生产 JAR 自带嵌套库，不依赖这项 dev 配置。
- `run/` 里的证书 / 配置 / 日志 / 世界都属于本地测试数据：不要提交，不要用来连正式服；测试完确认端口释放。

## 5. 受限网络 / 本地 Maven 镜像

`settings.gradle` 在仓库内发现 `.research/local-maven` 目录时会把它加为最高优先的 Maven 仓库。开发机曾因 `maven.neoforged.net` 超时，把 Gradle 缓存中的构件整理到该目录后离线构建成功：

- `.research/` 整个目录被 `.gitignore` 忽略，**不进入提交**；在新 worktree 需要时从主工作区复制到该 worktree 的 `.research/local-maven`（不要改主工作区），或让正常网络解析依赖。
- 使用本地镜像时可加 `--offline`；正常公网环境无需这些步骤，也不要提交缓存 / 镜像。
- 若 `createMinecraftArtifacts` 因上游超时失败（不是测试失败），先解决网络或配置本地镜像后重试。

## 6. 常见构建问题

| 症状 | 处理 |
|---|---|
| `UnsupportedClassVersionError` / toolchain 要求 Java 21 | 设 `JAVA_HOME` 为 JDK 21、把 `$env:JAVA_HOME\bin` 放到 `PATH` 前；检查 `java -version` |
| Linux 上 `./gradlew: Permission denied` | `a03606b` 中 `gradlew` 在 Git 里是 `100644`（无可执行位）；可临时 `chmod +x gradlew` 或 `sh gradlew ...`。Phase 6E 将补可执行位并接入 Linux CI；在此之前 Linux 本地构建未列入已验证基线 |
| `createMinecraftArtifacts` 超时 / 上游不可达 | 见 §5；检查是否需要本地镜像 / 换网络；不是代码失败 |
| `NoClassDefFoundError: org/bouncycastle/...`（仅 dev run） | 保留 `build.gradle` 的 `additionalRuntimeClasspath` 配置；见 §4 |
| 全量测试后 `docs/evidence/spill-*.log` 有改动 | 测试会重写这些证据；如非有意更新，`git checkout -- docs/evidence` 还原后再提交 |
| 测试偶发 Windows 临时目录删除失败 | 单独重跑该类确认；属于已记录的句柄抖动，不要跳过测试来“通过” |
| dev 服务端占了 25565 | 立刻停止；把 dev `run/server.properties` 的 `server-port` 改成 25570 或其它空闲端口；仓库默认 dev 不应使用正式服端口 |

## 7. 提交前自检

1. 在本次改动的 worktree 内运行 `gradlew.bat clean build --no-build-cache --no-daemon --console=plain`，确认 `BUILD SUCCESSFUL` 与测试汇总为 0 failures / 0 errors。
2. 核对 `build/libs/lsf_quic-<mod_version>.jar` 的 size / SHA-256（以及需要时的内容）；不要把 `build/` 加入提交。
3. `git status --short`：只包含你负责的文件；恢复被测试改写的 `docs/evidence`；不要提交 `run/`、`logs/`、`.research/`、`*.pem`、`*.key`。
4. 若是发布 / tag 场景，按 [release-process.md](release-process.md) 执行 preflight、归档 test XML 与 checksums；当前基线缺 `LICENSE` / `CHANGELOG.md` 时不要绕过发布门槛。
5. 没有明确授权时不要 `git push`；不要触碰正在运行的正式 25565 进程 / 数据。

## 8. 相关文档

- [contributing.md](contributing.md) — 协作、分支 / worktree、证据与文档规则
- [release-process.md](release-process.md) — CI / Release 流程（Phase 6E）
- [../testing.md](../testing.md) · [../testing-phase4-final.md](../testing-phase4-final.md) · [../testing-phase4e-pin.md](../testing-phase4e-pin.md) · [../testing-phase4f-compat.md](../testing-phase4f-compat.md)
- [../deployment/configuration.md](../deployment/configuration.md)
