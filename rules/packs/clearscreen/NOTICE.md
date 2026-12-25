# 来源与许可

本可选规则文件的三条条件来自净屏项目（ClearScreen），MIT 许可。来源固定提交 [710d3704e60cebb48a57f1a82d7f9eec3104efe7](https://github.com/jeagsdg/android-ad-cleaner-mobile/tree/710d3704e60cebb48a57f1a82d7f9eec3104efe7)，[上游完整 LICENSE](https://github.com/jeagsdg/android-ad-cleaner-mobile/blob/710d3704e60cebb48a57f1a82d7f9eec3104efe7/LICENSE) 的原文保存为 [LICENSE-MIT.txt](LICENSE-MIT.txt)。上游 [NOTICE](https://github.com/jeagsdg/android-ad-cleaner-mobile/blob/710d3704e60cebb48a57f1a82d7f9eec3104efe7/NOTICE.md) 明确说明 reviewed-360.json 中的判定条件为其依据公开原生控件样本独立编写的内容。

采用 [reviewed-360.json](https://github.com/jeagsdg/android-ad-cleaner-mobile/blob/710d3704e60cebb48a57f1a82d7f9eec3104efe7/vendor/gkd-splash-reference/reviewed-360.json) 的三条明示开屏条件，仅保留已经证实可完整表达的应用、原生资源 ID、版本、Activity、必备广告控件及明确 TextView 叶节点跳过动作。不复制原始 GKD 订阅、原始快照、快照正文、图片、截图或其他规则。

| 包名 | 源样本所标应用版本 | 上游样本标识（仅用于溯源） |
| --- | --- | --- |
| com.meizu.flyme.flymebbs | 6.5.0 | 13213487 |
| com.didikee.gifparser | 3.6.4 | 12674390 |
| com.baidu.baike | 5.3.8.0 | 12755714 |

适配比原条件更严格：仅允许该精确应用版本与开屏窗口，必须有可见广告上下文及额外的必备控件，无受保护界面；仅允许目标自身语义点击，不点击可点击父节点、不使用坐标、每次启动至多一次尝试。拒绝了包含层级关系、其他动作、缺少明确来源条件的规则。未安装或操控这些第三方应用，不保证实机命中率或其他版本可用。规则 JSON 独立于 APK，保持原 MIT 许可；清屏代码遵循仓库的 GPL-3.0 许可和既有例外。

此次集中审查 reviewed-360.json 中 164 条开屏记录，其中 19 条使用当前可表达的 TextView 叶节点和专门开屏 Activity 形态；5 条缺少必备证据控件，其余 11 条位于金融、交易、付费内容或学习考勤相关应用，保守不收录，仅余上述 3 条。其余不同形态的 145 条暂不转换，而非弱化谓词。另检查 reviewed-350.json 22 条开屏记录，没有同一形态。
