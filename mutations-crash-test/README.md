# mutations-crash-test

This module checks that no write is lost or applied twice when the system ends an app while writes
wait in the mutation journal. The app writes and sends until its process is killed. The test starts it
again on the same database, many times. Then the app sends the writes that still wait, and compares its
database with the server.

The server runs in the app's process and saves its data in a database file of its own. `CrashTestApp`
is the shared part. Each platform kills it in its own way:

| Test | Starts | How the process ends |
| --- | --- | --- |
| `JvmCrashTest` | 10 | `Process.destroyForcibly` |
| `AndroidCrashTest` | 100 | `Process.killProcess` on the app's process |
| `CrashTestUITests` for iOS | 50 | `XCUIApplication.terminate` |

The workflow `store6-crash-tests.yml` runs all three tests. It uses an Android emulator and an iOS
simulator, so run the last two tests on a phone too before a stable release.

## Android phone

1. Turn on USB debugging on the phone, and connect it to your computer.
2. Run this command:

   ```shell
   ./gradlew :mutations-crash-test-android:connectedDebugAndroidTest
   ```

## iPhone

1. Turn on developer mode on the iPhone, and connect it to your Mac.
2. Open `mutations-crash-test/iosApp/CrashTest.xcodeproj` in Xcode.
3. For the targets `CrashTestApp` and `CrashTestUITests`, choose your team under **Signing & Capabilities**.
   If Xcode says that a bundle identifier is not available, change it.
4. Choose the iPhone as the destination, and choose **Product > Test**.

Step 3 changes `project.pbxproj`. Don't commit that change.
