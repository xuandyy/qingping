# 外部开屏规则：哪些能安全转成清屏原生格式？

**目前没有发布可导入的第三方转换包。** 清屏 v1.1.0 的 24 个内置应用规则保持不变。本目录供维护者做离线准入检查，不是订阅地址，里面的文件不需要导入手机。

## 核对了哪些来源

下列为固定版本的公开文件。只分析包名、规则条件和动作，**不下载快照、广告图或用户界面数据**。表中许可证是该提交仓库的声明，不是对每一条历史贡献的再分发授权。当前不收录第三方规则正文。

| 来源（固定快照） | 仓库许可 | 本次筛查 | 不能直接转换的原因 |
| --- | --- | --- | --- |
| [甘霖 GKD v72](https://github.com/ganlinte/GKD-subscription/blob/4746d192b4c57a4b62ed92a7f5deaf79e64fa811/dist/ganlin_gkd.json5) | [MIT](https://github.com/ganlinte/GKD-subscription/blob/4746d192b4c57a4b62ed92a7f5deaf79e64fa811/LICENSE) | 106 个包、152 条 | 139 条依赖时限、次数等，另外 13 条限定页面或版本。订阅致谢其他来源，不能只凭总仓库许可证批量转发。 |
| [木七 GKD v56](https://github.com/yanmuq/muqi_gkd/blob/10cbecd77cac5243e19a34017cbcc74989bee1a5/dist/gkd.json5) | [GPL-3.0](https://github.com/yanmuq/muqi_gkd/blob/10cbecd77cac5243e19a34017cbcc74989bee1a5/LICENSE) | 10 个包、11 条 | 11 条都依赖时限、次数或重置条件。 |
| [Bypass Ads 内置开屏包 v2](https://github.com/cuppur/bypass-ads/blob/f9fd685f9e561df36bb348c574ce6bdda3da2566/app/src/main/assets/bypass_splash_rules.json) | [GPL-3.0](https://github.com/cuppur/bypass-ads/blob/f9fd685f9e561df36bb348c574ce6bdda3da2566/LICENSE) | QQ 音乐、2 条 | 都要求目标自身可点击，并指定中心点击。保留文字但舍弃这两个条件会改变点击目标。 |
| [净屏社区包 v1](https://github.com/jeagsdg/android-ad-cleaner-mobile/blob/710d3704e60cebb48a57f1a82d7f9eec3104efe7/app/src/main/assets/community-v1.json) | [MIT](https://github.com/jeagsdg/android-ad-cleaner-mobile/blob/710d3704e60cebb48a57f1a82d7f9eec3104efe7/LICENSE) | 18 个包、18 条 | 18 条均同时限制 Activity 和控件 ID。只保留 ID，别的页面复用该 ID 就可能误触。 |
| [李跳跳自定义规则](https://github.com/743859910/LiTiaoTiao_Custom_Rules/blob/19f2709ed2c63271cba6f18976bda4340e6b3984/LiTiaotiao_Custom_Rules.txt) | [MIT](https://github.com/743859910/LiTiaoTiao_Custom_Rules/blob/19f2709ed2c63271cba6f18976bda4340e6b3984/LICENSE) | 328 个包记录，不计入规则数 | 全部使用数字哈希标识包。文件未给出原包名，不从哈希反猜目标。 |

前四份合计 **128 个不重复应用、183 条明示应用规则，0 条通过**。GKD 筛查口径为应用组名称包含「开屏广告」且不包含「小程序」，不含全局匹配、非开屏功能和来源里的其他组。拒绝原因只按首要一项计数，不意味着没有其他限制。不是对所有订阅的穷举，也不是拦截成功率。

## 为什么不能把 ID 或“跳过”提出来就算移植成功？

v1 每个包一条配置；其中控件 ID 可以独立触发匹配，并不要求同时符合关键词。设置页的“导入成功”不验证外来字段的语义。用合成节点走实际导入器和匹配器得到：

- 完整控件 ID 在指定包的启动窗口可以命中；不同包、相似 ID、不可见、未启用或文字命中排除项时不命中。
- 给原生 JSON 生塞 `activityIds` 和 `matchTime` 后仍可通过预览，但它们没有进入有效规则。同包不同 Activity 在启动窗口仍可能命中；普通页面出了窗口不命中，而识别为广告 Activity 的页面仍可能命中。
- 控件自身不可点时会寻找可点父节点；与原规则要求“这个控件必须可点”不是同一件事。
- 导入另一份包会替换之前的外部包；外部规则与内置规则同包且已启用时，会替代该包的整条内置规则，不是补充一条条件。对本批来源，不建议导入手工删减出的包。

## 维护者怎么复查

从表里固定提交的文件页面保存 **Raw** 文件。只把文件交给工具读，不执行上游代码。普通 JSON 只需 Python 3.9+；JSON5 可在临时虚拟环境预装 `json5==0.12.1`，或先用可信 JSON5 解析器在本地转为严格 JSON。用严格 JSON 时输出的 SHA-256 是转换后文件的散列，不是原文件散列。

```sh
python3 rules/audit.py gkd /path/to/bypass_splash_rules.json
python3 rules/audit.py gkd /path/to/ganlin_gkd.json5
python3 rules/audit.py gkd /path/to/gkd.json5
python3 rules/audit.py community /path/to/community-v1.json
python3 rules/audit.py ltt /path/to/LiTiaotiao_Custom_Rules.txt
python3 -B -m unittest discover -s rules
./gradlew --offline :app:testDebugUnitTest --tests '*ExternalPackCompatibilityTest'
```

`--details` 列出每条筛查记录的包标识、组标识和首要原因。工具不联网、不触摸手机、不生成规则包；返回码 0 表示读完文件，不表示能导入。未知条件不当作已支持。即便有条目只剩纯 ID 而被标成 `manual-only`，仍须人工核对来源、继承的默认行为、点击目标、受保护页面和与内置规则的冲突。

**将来什么时候值得收录？** 能完整表达原条件时，逐条固定来源提交、作者/授权链、原完整许可和适用版本，记录正反例及是否实机验证，再提供独立的可选 JSON。若新版本需要精确限定 Activity、在指定时间内最多触发一次，或只点目标而不点父控件，应先给这些限制建立明确的格式和回归测试；旧版不能静默忽略新条件。不为增加数量而放宽开屏范围、引入固定坐标或全局关键词。
