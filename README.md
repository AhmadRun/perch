# Perch

Your Android phone and your [Omarchy](https://omarchy.org) laptop, working together. In English and Arabic.

<p>
  <img src="pictures/popup.png" width="300" alt="The popup in the Omarchy bar: phone battery, a grid of features and phone notifications">
  <img src="pictures/home.png" width="225" alt="The home page of the app: fastfetch of the laptop and the features as folders">
</p>

- Send files both ways. The other side always asks before it saves.
- Shared clipboard, and open links on the other device
- Phone notifications on the laptop, with reply
- Answer calls, and read and send SMS, on the laptop
- See and use the phone screen on the laptop
- Use the phone as a touchpad, keyboard and media remote
- Control your Omarchy plugins from the phone, and make simple rules
- See the fastfetch of your laptop on the phone

The phone and the laptop talk directly, over Wi-Fi or Bluetooth, and the connection is encrypted. There is no account and no server.

<p>
  <img src="pictures/incoming.png" width="225" alt="The phone asks before it saves a file from the laptop">
  <img src="pictures/remote.png" width="225" alt="The phone as a touchpad and keyboard for the laptop">
  <img src="pictures/rules.png" width="225" alt="Simple rules, such as: when a call starts, show a notification">
</p>

The colors follow your Omarchy theme.

## Install

**1. On the laptop**

```bash
omarchy plugin add https://github.com/AhmadRun/perch --enable
```

Click the phone icon in the bar, then **Finish setup**. It needs no password.

**2. On the phone** (Android 12 or newer)

Download the `.apk` file from [Releases](https://github.com/AhmadRun/perch/releases) and open it.

**3. Pair**

Open Perch on the phone and press **Pair with the laptop**. On the laptop, click the phone icon and **Pair a phone**. Scan the code and check that both show the same number.

## Update

```bash
omarchy plugin update io.github.ahmadrun.perch
```

The popup then shows **Update now** for the laptop program. On the phone, install the new APK over the old one.

## Remove

```bash
~/.config/omarchy/plugins/io.github.ahmadrun.perch/install.sh --remove
omarchy plugin remove io.github.ahmadrun.perch
```

## Good to know

- The phone screen needs `scrcpy` and Wireless debugging. Perch can turn debugging on only while the screen is open, if you allow it once from a computer:
  `adb shell pm grant io.github.ahmadrun.perch android.permission.WRITE_SECURE_SETTINGS`
- The ready program is for x86_64. On other computers `install.sh` builds it, which needs Rust.
- Tested on a Nothing Phone (1).

## Build

```bash
./install.sh --build                                      # laptop
cd phone && mise exec -- gradle :app:assembleDebug        # phone
```

`plugin/` is the bar popup, `laptop/` the service (Rust), `phone/` the app (Kotlin), and `plugins/` the phone parts of other Omarchy plugins.

## License

MIT. The fonts have their own licenses in `phone/licenses/`.
