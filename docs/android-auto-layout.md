# Android Auto display modes

### Which mode should I open?

The launcher entries differ in what they draw and where they draw it. The table assumes Android Auto already lists Fermata on the head unit.

| Entry | What you see | Required for this mode |
| --- | --- | --- |
| Fermata Auto | Fermata's player, folders and add-ons in the regular AA app area. | Neither module |
| Fermata FS | Fermata draws its own interface at the size of the fullscreen AA surface. Text fields can use the AA keyboard. The phone display can sleep. | Neither module |
| Fermata Mirror | The phone screen, scaled to fit the regular AA app area. | Android screen capture permission |
| FS Fermata Mirror | The same phone screen, scaled to fit the fullscreen AA surface. Text sharpness still depends on the phone image and scaling. | Android screen capture permission |
| Fermata Desktop | A separate Android display with its own app picker. Apps such as Home Assistant render at the dimensions AA supplies. Home returns to the picker. | Running Shizuku with access granted to Fermata |

### The same film in three modes

Upstream 2.0.2 offers phone mirroring in the regular AA pane. Its source includes the fullscreen mirror service, but disables the template declaration used to expose it. The fullscreen option restores that entry and adds two ways to draw directly at the car surface size: **Fermata FS** for the player itself, and **Fermata Desktop** for independently launched Android apps.

**Steering-wheel controls.** In the maintainer’s Smart #1 with a Pixel 7 Pro (Android 17, Android Auto 18.3), the steering-wheel controls worked in all six modes: Fermata, Mirror and Desktop, each in its regular and fullscreen view. For example, pressing the next-track button advanced to the next YouTube video even with looping enabled. The role of Fermata Media Service in handling that input on this setup is unknown. [Maintainer’s vehicle report](https://github.com/AndreyPavlenko/Fermata/issues/854#issuecomment-7438348211)

![The same 16:9 test film occupies part of a split pane in Mirror, a larger rectangle in FS Mirror, and almost the entire head unit in Desktop.](images/mirror-modes.webp)

| Mode | When to choose it | Trade-off |
| --- | --- | --- |
| **Fermata Mirror** | Keep the current phone app and a second AA pane, such as navigation, visible together. | The smaller pane and the phone's aspect ratio both limit the picture. The phone display stays active. |
| **FS Fermata Mirror** | Continue the same phone session on a larger surface. Android screen capture works without Shizuku. | The head unit still receives the whole phone image, including any black bars around the video. |
| **Fermata Desktop** | Give an app a separate Android display at the size reported by AA. A 16:9 video can fill the available 16:9 area. | Requires Shizuku and an app that supports launching on a secondary display. The app opens on the desktop as a separate task. |

The emulator phone was **3120 × 1440** in landscape. A 16:9 video fits into **2560 × 1440** on that phone. Fitting the entire phone into a **1919 × 1080** car surface produces a video about **1575 × 886**. Desktop gives the player **1919 × 1080** to lay out the video and its text directly. A lower-resolution source video still has its original level of detail.

![Two equal-sized crops of the small player text, enlarged two times with nearest-neighbour scaling so the source pixels are visible.](images/mirror-text-detail.png)

The figures use an original 1080p test clip with text drawn by the Android player used for this comparison. The phone-mirror images were captured using Android MediaProjection with the same virtual-display settings as Fermata. The desktop images came from the Shizuku desktop service. The gray areas show space outside the app on a **1920 × 1080** head unit. The split pane is an illustrative **1152 × 1050**. The fullscreen sizes below were measured in the vehicle. The captures precede AA transport encoding, which can also affect sharpness.

### What Shizuku and Xposed enable

On the first launch of the Android Auto build on the phone, Fermata checks whether it can reach Shizuku, whether access is granted, and whether the AA host confirms its fullscreen hook. It shows a one-time notice if a feature is unavailable or unconfirmed. A stopped AA host cannot answer the check. You can dismiss the notice and use the player. Desktop shows setup guidance if Shizuku is unavailable. The fullscreen sidebar button appears once the host confirms support.

* **Shizuku** gives the Desktop service the privileges to create and resize the virtual display, launch apps on it and send touch input to that display. Shizuku can run with shell privileges through ADB or with root. If you start it through ADB, start it again after rebooting the phone.
* **Xposed** lets Fermata change the layout drawn by Android Auto. On the tested rooted Pixel, LSPosed loads the Fermata module into Android Auto. In any of the three fullscreen entries, the sidebar button can then collapse and restore the AA navigation bar. The fullscreen corner-radius slider scales the radius AA chooses for each app window. Use 0% for square corners, 50% for half the original radius or 100% for the AA default. Existing square-corner settings migrate to 0%. The hook also halves the opacity of the circular backgrounds behind Fermata's navigation buttons. The bundled AA version codes are `177663684`, `182664604`, `183164844`, `183164954` and `183165004`. The regular and split-screen layouts keep the standard AA bar.
* **Both together** give you the independent Desktop plus the sidebar and corner controls. Shizuku alone gives Desktop the full area AA normally allocates. Xposed alone enables the layout controls in Fermata FS and FS Fermata Mirror. Normal media playback and Fermata's own interface work independently of both.
* **Phone mirroring** uses Android's MediaProjection screen capture. For input into other apps, Fermata can use its accessibility service or forward events through Xposed when enabled for the target app. Capturing the phone screen itself requires neither Shizuku nor Xposed.

#### Updating the AA layout profiles

Fermata includes profiles for the AA builds listed above. When AA updates, Fermata first looks for that exact build, then checks whether an existing profile still matches the layout classes, window types and method signatures. If those checks fail, the fullscreen screens keep AA’s normal layout and the sidebar button stays hidden.

In builds configured with a profile repository, with **Check for updates on startup** enabled, opening Fermata on the phone checks for a missing or newer **Fermata AA Layout Profiles** package at most once per day. Fermata downloads it, checks the package name, version and signing certificate, then opens Android’s installer. Confirm the installation on the phone. Android may ask you to allow Fermata to install apps. Restart Android Auto after installation so its projection process reads the new profile. The profile package contains symbol mappings, needs no Xposed scope of its own and can be updated independently of the player. An offline phone continues to use its installed or bundled profiles.

For maintainers, add the verified names in `layout-profiles/src/main/assets/aa-layout/v1/<AA version code>.properties` and increment `layout-profiles/version.txt`. Build with `./gradlew :layout-profiles:assembleRelease` using the player’s signing key and package suffix. Publish the APK as `fermata-layout-profiles.apk` on a GitHub release tagged `layout-profiles-<version>` before publishing the new version file on `master`. The phone checks the repository configured by `AA_PROFILE_REPOSITORY`. Leave this property unset in builds that do not distribute signed profiles. A change to AA’s layout behavior or to the hook signatures can still require a Fermata code update.

The profile for AA `183165004` lists the layout and button class names, methods, fields, window roles and resource names supported by this player. Store their exact names in UTF-8. Older profiles use the original defaults for omitted optional entries.

**Whole-phone screen capture over ADB.** For **Fermata Mirror** and **FS Fermata Mirror**, connect the phone to a computer authorized for USB debugging. Replace `YOUR_FERMATA_PACKAGE` with the installed application ID and run the following command on the computer to allow screen projection for Fermata.

```sh
adb shell appops set YOUR_FERMATA_PACKAGE PROJECT_MEDIA allow
```

Open either Mirror entry. If Android asks what to share, select **Entire screen** to keep mirroring when you switch apps. Desktop draws on a separate virtual display and works independently of this permission.

In fullscreen, tap **⋯** to show the available navigation buttons and tap it again to hide them. The menu works without Xposed and does not request a sidebar resize. Turn off **Group fullscreen controls under one menu button** in the Android Auto interface settings to keep the buttons visible.

**Start fullscreen with the Android Auto sidebar collapsed** sets the initial position for the three fullscreen entries. It defaults to off and uses the same optional Xposed hook as the sidebar button. A manual toggle takes priority during the session and for 90 seconds after leaving fullscreen, so returning from the reversing camera restores your choice. Entering a regular Fermata mode clears this temporary choice.

On the phone, open Fermata's Android Auto interface settings to choose **Start app for mirroring**. Both phone mirrors and Desktop open the app picker by default and share the same optional startup app. **Dim phone display to minimum while mirroring** applies to those same three entries. Grant Android's permission to modify system settings to use dimming. Fermata restores the previous brightness settings after the session.

When AA returns from a reversing camera or another temporary interruption, Desktop requests a fresh drawing surface if needed. While visible, it checks the virtual display and output every four seconds. A surface replacement can preserve the running app. If the virtual display itself has disappeared, Fermata creates another one and starts the desktop launcher. These recovery cases were exercised in the Android emulator.

### How much fullscreen space is available?

These are desktop surface sizes measured on a Pixel 7 Pro connected to a 1920 × 1080 head unit. Other displays and AA layouts can supply different dimensions.

| Desktop configuration | Measured size |
| --- | --- |
| AA sidebar visible | 1785 × 1050 px |
| Sidebar collapsed, with AA's previous padding | 1904 × 1050 px |
| Sidebar collapsed, with padding removed | **1919 × 1080 px** |

![Desktop with the AA sidebar open and collapsed. The gray region at the left of the first frame shows the space reserved by AA.](images/desktop-sidebar.webp)

Both panels use the same head-unit scale. With the sidebar open, AA reserves a strip on the left and padding on three sides. Collapsing it through the Fermata Xposed module returns that space to the app. Shizuku then resizes the running desktop to the new bounds.

Removing the padding recovered 15 columns and 30 rows compared with the earlier collapsed layout. The remaining column belongs to AA's sidebar window. On the tested AA layouts the window validator requires a positive size, so Fermata leaves that window one physical pixel wide (one pixel high for a bottom bar). An experiment that closed the window entirely caused repeated redraws and the sidebar reappeared in the vehicle. The one-pixel window keeps the sidebar toggle reversible.
