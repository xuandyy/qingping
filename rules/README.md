# 外部开屏规则：哪些能安全转成清屏原生格式？

**新增可选限定开屏规则包（schema v2）**：[净屏精选规则及许可](packs/clearscreen/NOTICE.md)，[下载 JSON](packs/clearscreen/splash-v2.json)。自 v1.1.1 起支持 v2（旧版 v1.1.0 APK 不支持），自 **v1.2.0** 起扩充 `ocrRules` 并支持一键导入/导出；不会自动更新或内置到安装包。24 个内置应用规则保持不变。

## 使用方式与范围

从上方链接保存 Raw JSON 到手机文件目录，在清屏中进入「设置 → 规则治理与外部导入 → 规则管理与自定义词」，点击导入并预览通过校验的条目后确认；可逐条禁用或清空外部包，也可在「OCR 自定义词」标签一键导出自定义规则包（v2 JSON）。导入同一文件是替换外部包，不是叠加。如已有自定义外部包，请先备份其原文件。

v2 支持 `appRules`（含 `packageName`、`appName`、多个合法 `viewIds`、`keywords` 与**可选的 `scope`**，`activityName`、`versionName`、`evidenceViewId` 均为可选）以及 **v1.2.0 新增的 `ocrRules`**（仅含包名/全局标记、跳过词、广告证据词与粗略区域，不含任何截图或纯坐标）。所有外部规则与本地自定义词均受写死的三道底层安全护栏约束：**① 敏感/受保护页面一票否决；② 危险词与高风险通用词禁止作为跳过词；③ 坚决不做纯盲点坐标点击**（拒绝 `tapPoint`、`x`/`y`、`bounds`、`rect`、`coordinates` 等任何坐标字段）。与内置规则同包名时允许预览并覆盖内置（禁用外部规则后立即回退内置）；单条不合格仅跳过该条并展示原因，不再因一条异常拒收整份文件。v1 合规规则继续兼容，未知字段不再静默忽略。

## schema v2 `ocrRules` 字段说明（v1.2.0+）

v2 根对象除原有 `schemaVersion`（须为 `2`）、`bundleName` / `name`、`bundleVersion` / `version`、`importedAtMs`、`appRules` 外，支持可选的 `ocrRules` 数组（上限 200 条；`appRules` 与 `ocrRules` 至少须有一条有效规则，允许只含 `ocrRules`）。一键导入/导出仅包含文本词条与粗略区域提示，**绝不包含截图或像素坐标**。

`ocrRules` 单条对象仅允许以下 5 个字段（未知字段或任意坐标键如 `tapPoint`、`x`、`y`、`tapX`、`tapY`、`bounds`、`rect`、`coordinates` 会导致该条被拒绝）：

| 字段 | 类型 | 必填 | 说明与校验规则 |
| --- | --- | --- | --- |
| `packageName` | `string \| null` | 否 | 目标应用包名；省略、`null`、空串或 `"*"` 表示全局生效。指定包名时须符合合法包名格式，且禁止受保护系统/支付/银行/微信/支付宝/清屏自身包名；同一规则包内作用域不可重复。 |
| `appName` | `string` | 否 | 展示用应用名称，最长 64 字符。 |
| `skipKeywords` | `string[]` | 否* | 补充跳过词，单条最多 10 个，每词 2–12 字符，须含字母/汉字且无控制字符；禁止高危词、商业诱导词、通用导航词及内置安全排除短语。 |
| `adEvidenceKeywords` | `string[]` | 否* | 补充广告证据词，单条最多 15 个，每词 2–16 字符，须含字母/汉字且无控制字符；禁止常见应用导航/弹窗通用词（如“首页”“我的”“确定”“跳过”等）。 |
| `regionHint` | `string` | 否 | 跳过按钮粗略区域提示，省略或 `null` 时默认为 `any_top`。仅接受：`any_top`（顶部区域）、`top_right`（右上角）、`top_center`（顶部居中）、`top_left`（左上角）、`bottom_right`（右下角）。 |

\* `skipKeywords` 与 `adEvidenceKeywords` 至少须有一项包含通过安全校验的词条。

OCR 对 `adEvidenceKeywords` 使用包含匹配。例如「独家冠名」能匹配「本期节目由星空旅行独家冠名呈现」。内置的「翻转手机」「互动广告」和「已Wi-Fi预加载」也支持包含匹配，Wi-Fi 忽略大小写且连字符可省略。含「免广告」等排除语的整行不能提供广告证据。

`skipKeywords` 在去除倒计时等装饰后按整词匹配。广告证据词不会变成点击目标，按钮自身及其重叠的识别框也不能为它提供自定义广告证据。

最小示例：

```json
{
  "schemaVersion": 2,
  "bundleName": "自定义 OCR 规则示例",
  "bundleVersion": "1.0",
  "ocrRules": [
    {
      "packageName": "com.example.demo",
      "appName": "示例应用",
      "skipKeywords": ["略过广告"],
      "adEvidenceKeywords": ["品牌特约"],
      "regionHint": "top_right"
    }
  ]
}
```

本批引用净屏项目明确独立编写的 reviewed-360.json 规则，而不是宽松社区导入摘要。三条都提供完整独立条件及版本；不包含需要层级关系、其他动作、未知条件的条目。不宣称第三方实机命中，实际样本仅用于溯源。原许可证与详细来源位于包目录。

## 历史 v1 审查

## 核对了哪些来源

下列为固定版本的公开文件。只分析包名、规则条件和动作，**不下载快照、广告图或用户界面数据**。表中许可证是该提交仓库的声明，不是对每一条历史贡献的再分发授权。该次 v1 核查未收录第三方规则正文。

| 来源（固定快照） | 仓库许可 | 本次筛查 | 不能直接转换的原因 |
| --- | --- | --- | --- |
| [甘霖 GKD v72](https://github.com/ganlinte/GKD-subscription/blob/4746d192b4c57a4b62ed92a7f5deaf79e64fa811/dist/ganlin_gkd.json5) | [MIT](https://github.com/ganlinte/GKD-subscription/blob/4746d192b4c57a4b62ed92a7f5deaf79e64fa811/LICENSE) | 106 个包、152 条 | 139 条依赖时限、次数等，另外 13 条限定页面或版本。订阅致谢其他来源，不能只凭总仓库许可证批量转发。 |
| [木七 GKD v56](https://github.com/yanmuq/muqi_gkd/blob/10cbecd77cac5243e19a34017cbcc74989bee1a5/dist/gkd.json5) | [GPL-3.0](https://github.com/yanmuq/muqi_gkd/blob/10cbecd77cac5243e19a34017cbcc74989bee1a5/LICENSE) | 10 个包、11 条 | 11 条都依赖时限、次数或重置条件。 |
| [Bypass Ads 内置开屏包 v2](https://github.com/cuppur/bypass-ads/blob/f9fd685f9e561df36bb348c574ce6bdda3da2566/app/src/main/assets/bypass_splash_rules.json) | [GPL-3.0](https://github.com/cuppur/bypass-ads/blob/f9fd685f9e561df36bb348c574ce6bdda3da2566/LICENSE) | QQ 音乐、2 条 | 都要求目标自身可点击，并指定中心点击。保留文字但舍弃这两个条件会改变点击目标。 |
| [净屏社区包 v1](https://github.com/jeagsdg/android-ad-cleaner-mobile/blob/710d3704e60cebb48a57f1a82d7f9eec3104efe7/app/src/main/assets/community-v1.json) | [MIT](https://github.com/jeagsdg/android-ad-cleaner-mobile/blob/710d3704e60cebb48a57f1a82d7f9eec3104efe7/LICENSE) | 18 个包、18 条 | 18 条均同时限制 Activity 和控件 ID。只保留 ID，别的页面复用该 ID 就可能误触。 |
| [李跳跳自定义规则](https://github.com/743859910/LiTiaoTiao_Custom_Rules/blob/19f2709ed2c63271cba6f18976bda4340e6b3984/LiTiaotiao_Custom_Rules.txt) | [MIT](https://github.com/743859910/LiTiaoTiao_Custom_Rules/blob/19f2709ed2c63271cba6f18976bda4340e6b3984/LICENSE) | 328 个包记录，不计入规则数 | 全部使用数字哈希标识包。文件未给出原包名，不从哈希反猜目标。 |

前四份合计 **128 个不重复应用、183 条明示应用规则，0 条能无损转为 v1**。GKD 筛查口径为应用组名称包含「开屏广告」且不包含「小程序」，不含全局匹配、非开屏功能和来源里的其他组。拒绝原因只按首要一项计数，不意味着没有其他限制。不是对所有订阅的穷举，也不是拦截成功率。

## 为什么不能把 ID 或“跳过”提出来就算移植成功？

v1 每个包一条配置；其中控件 ID 可以独立触发匹配，并不要求同时符合关键词。设置页的“导入成功”不验证外来字段的语义。用合成节点走实际导入器和匹配器得到：

- 完整控件 ID 在指定包的启动窗口可以命中；不同包、相似 ID、不可见、未启用或文字命中排除项时不命中。
- 旧版 v1 给原生 JSON 生塞 `activityIds` 和 `matchTime` 后仍可通过预览，但它们没有进入有效规则（当前源码已拒绝这些字段）。同包不同 Activity 在启动窗口仍可能命中；普通页面出了窗口不命中，而识别为广告 Activity 的页面仍可能命中。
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

**后续什么时候值得扩大收录？** 能完整表达原条件时，逐条固定来源提交、作者/授权链、原完整许可和适用版本，记录正反例及是否实机验证，再提供独立的可选 JSON。若新版本需要精确限定 Activity、在指定时间内最多触发一次，或只点目标而不点父控件，应先给这些限制建立明确的格式和回归测试；旧版不能静默忽略新条件。不为增加数量而放宽开屏范围、引入固定坐标或全局关键词。
