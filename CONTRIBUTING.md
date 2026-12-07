# Contributing to TeleEndless

Thank you for helping. Bug reports, ideas and pull requests are welcome.

## Reporting a bug

Use [New issue](https://github.com/hasibullakhan/TeleEndless/issues/new/choose) and fill in the form. The most useful details are the TeleEndless version, your phone and Android version, the exact steps, and a screenshot. For Gallery backup problems, add a screenshot of *Gallery backup settings › Status details*.

Never put your phone number, Telegram login code, Vault password or Vault recovery code in an issue.

## Building the app

See the "Build from source" section in the [README](README.md). Briefly: Android Studio (or Gradle 9.3.1) with JDK 17 and the Android SDK; `gradle assembleDebug` builds, `gradle :app:testDebugUnitTest` runs the unit tests.

## Pull requests

- One topic per pull request; describe what changed and why.
- Pure logic should have a unit test (see `app/src/test`).
- Never commit keystores, passwords, tokens or API secrets. `*.jks` and `debug.keystore*` are git-ignored.
- Do not change the application id `com.awd.teledrive`: it would become a different app.
- User-facing text goes in `res/values/` and, when you can, `res/values-bn/` (English and Bengali) like the existing strings.
- **Releases are made by the maintainer.** Changing `versionName` / `versionCode` in `app/build.gradle.kts` on `main` publishes a release, so please leave those lines alone in pull requests.
- The name and logo are not part of the MIT license: see the [name and logo policy](TRADEMARK.md). Forks must use their own name, logo and application id.
- Security problems: see [SECURITY.md](SECURITY.md).
