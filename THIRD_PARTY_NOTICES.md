# 第三方组件与致谢

清屏自有代码按 [GPL-3.0-only](LICENSE) 发布，并适用 [ML Kit 链接例外](ML-KIT-EXCEPTION.md)。第三方组件的原许可不变。

| 组件 | 来源与许可 |
| --- | --- |
| AndroidX / Jetpack Compose、Kotlin、kotlinx.coroutines、Gradle Wrapper | Apache-2.0；上游 Android Open Source Project、JetBrains、Gradle 等版权所有，见 [Apache-2.0](licenses/Apache-2.0.txt)、[AndroidX](https://github.com/androidx/androidx)、[Kotlin](https://github.com/JetBrains/kotlin)、[Coroutines](https://github.com/Kotlin/kotlinx.coroutines)、[Gradle](https://github.com/gradle/gradle)。 |
| Shizuku API（api、provider、aidl、shared 13.1.5） | [Shizuku-API](https://github.com/RikkaApps/Shizuku-API)，MIT；[原始版权和许可证](licenses/Shizuku-API-MIT.txt)。清屏不内置 Shizuku 应用安装包。 |
| Google ML Kit 本地中文文字识别（16.0.1，含随包模型及必要运行时组件） | [ML Kit Terms of Service](https://developers.google.com/ml-kit/terms)；Google Play services / ODML SDK 组件遵循其 [Android SDK 条款](https://developer.android.com/studio/terms)。闭源 SDK 不由清屏重新授权，见链接例外。 |
| Google Firebase、DataTransport、Guava ListenableFuture、JSpecify 等传递依赖 | 各组件按上游许可证分发；Apache-2.0 项目见上方许可证文本。完整依赖解析可通过下文的 Gradle 命令查阅。 |

依赖及锁定版本见 [app/build.gradle.kts](app/build.gradle.kts)、[build.gradle.kts](build.gradle.kts)。解析发行版依赖树：

```bash
./gradlew :app:dependencies --configuration releaseRuntimeClasspath
```

设计参考：[Android-Touch-Helper](https://github.com/zfdang/Android-Touch-Helper)。保留其 [MIT 版权与完整许可](licenses/Android-Touch-Helper-MIT.txt)；此致谢不声称直接复用了特定源码。也感谢 [Bypass Ads](https://github.com/cuppur/bypass-ads) 在诊断、规则治理方面提供的设计参考。公开发行不包含未经授权转载的第三方规则包。

第三方软件的许可证、版权声明和适用条款以其上游版本为准；发布附件同时提供本文件及引用的各许可证。

## 独立外部规则（不随 APK 分发）

[净屏 ClearScreen 精选规则](rules/packs/clearscreen/NOTICE.md) 来自公开、明确独立编写的 MIT 开屏条件，规则包保留 [完整原 MIT 许可证](rules/packs/clearscreen/LICENSE-MIT.txt)；仅作为仓库中的独立可选文件分发，并不改变清屏自有代码许可。
