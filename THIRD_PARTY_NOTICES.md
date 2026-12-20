# Third-Party Notices

LSF QUIC Transport 0.1.0-alpha.1 通过 NeoForge Jar-in-Jar 原样分发以下第三方库（均位于 `META-INF/jarjar/`）：

| 组件 | 版本 | 许可证 | 上游 |
|---|---|---|---|
| Kwik | 0.12.5 | GNU LGPL v3 | https://github.com/ptrd/kwik |
| agent15 | 4.0 | GNU LGPL v3 | https://github.com/ptrd/agent15 |
| HKDF (at.favre.lib:hkdf) | 2.0.0 | Apache License 2.0 | https://github.com/patrickfav/hkdf |
| io.whitfin.siphash (io7m repackage) | 2.0.1 | MIT License | https://github.com/io7m-com/siphash-java |
| Bouncy Castle bcpkix-jdk18on | 1.78.1 | Bouncy Castle Licence (MIT-style) | https://www.bouncycastle.org/java.html |
| Bouncy Castle bcprov-jdk18on | 1.78.1 | Bouncy Castle Licence (MIT-style) | https://www.bouncycastle.org/java.html |
| Bouncy Castle bcutil-jdk18on | 1.78.1 | Bouncy Castle Licence (MIT-style) | https://www.bouncycastle.org/java.html |

- GNU LGPL v3: https://www.gnu.org/licenses/lgpl-3.0-standalone.html
- Apache License 2.0: https://www.apache.org/licenses/LICENSE-2.0
- MIT License: https://opensource.org/license/mit
- Bouncy Castle Licence: https://www.bouncycastle.org/licence.html

分发说明：上述 JAR 未被修改，且作为独立嵌套 JAR 保留在模组 JAR 中（未合并/重打包其类）；上游版权与许可证声明归各自作者所有。Kwik 与 agent15 由 Peter Doornbosch 编写并以 LGPL v3 发布；再分发时应随附相应许可证文本并保留从上游获取对应源码的途径。Bouncy Castle 由 The Legion of the Bouncy Castle Inc. 发布。

模组自身的 `mod_license` 元数据暂为 `All-Rights-Reserved` 占位；发布前请由项目所有者选择/填写正式许可证。
