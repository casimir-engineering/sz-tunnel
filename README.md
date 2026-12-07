# SZ Tunnel

An Android client for [AmneziaWG](https://docs.amnezia.org/documentation/amnezia-wg/) and WireGuard tunnels, with
per-app control. It is a fork of [amneziawg-android](https://github.com/amnezia-vpn/amneziawg-android).

<a href="https://github.com/casimir-engineering/sz-tunnel/releases/latest/download/SZTunnel.apk"><img src="https://img.shields.io/badge/Download%20for-Android-2ea44f?style=for-the-badge&logo=android&logoColor=white" alt="Download for Android" height="46"></a>

<p>
  <img src="docs/screenshots/apps.png" alt="The Apps screen: which apps use the tunnel, local network and blocking options" width="280">
  <img src="docs/screenshots/app-list.png" alt="Choosing the apps that connect directly, with search and quick-select buttons" width="280">
</p>

## Install

Open this page on your phone, tap the button above and open `SZTunnel.apk`. The first time, Android asks you to
allow installs from your browser. SZ Tunnel installs next to AmneziaWG without replacing it.

After that the app keeps itself up to date: it checks for a new version once a day and shows a notification with
what's new. **Settings › Check for updates** checks now.

## What it adds

Open **Apps** (the grid icon on the main screen). The choices apply to every tunnel.

- **All apps except…** Every app goes through the tunnel except the ones you list, which connect directly.
  On first start the list is filled with the installed apps from a built-in suggested list
  ([SuggestedApps.kt](ui/src/main/java/org/amnezia/awg/model/SuggestedApps.kt)). A suggested app you install later
  joins the list once; an app you remove from the list stays removed.
- **Only chosen apps.** Only the apps you list go through the tunnel. This mode keeps its own list.
- **Allow local network** (on by default). Private, link-local and multicast addresses (10/8, 172.16/12,
  192.168/16, 169.254/16, 224/4, fc00::/7, fe80::/10, ff00::/8) stay outside the tunnel, so devices on the same
  Wi-Fi stay reachable. Routes the config gives inside those ranges (such as the tunnel's own subnet) and the
  tunnel's DNS servers still go through the tunnel. Blocked apps can still reach the local network.
- **Block internet when no tunnel is connected** (off by default). When you turn the tunnel off, or it fails to
  start, apps stay offline until a tunnel connects: either **all apps** (except SZ Tunnel itself) or **only
  chosen** apps, from a list of its own. It also applies after the phone restarts. Works on every Android version.
- **Block internet while a tunnel is connected** (off by default, works in both modes). The apps you choose
  can't reach the internet at all while a tunnel is on. Needs Android 10 or later.

The app picker has a search bar, a button that selects every app whose name contains Chinese characters,
a button that selects the suggested apps, and a filter to show apps that have no home-screen icon.

Changing these settings while a tunnel is connected reconnects it when you leave the Apps screen.

## How blocking works

Blocked apps are routed into the tunnel like any other app. Before a packet is encrypted, the tunnel asks
Android which app owns the connection (`ConnectivityManager.getConnectionOwnerUid`, once per connection, cached)
and drops the packet if that app is blocked. Their connections never leave the phone (name lookups, which
Android makes on their behalf, still go out). The check only runs when at least one app is blocked.
Blocking covers the addresses the tunnel carries: with `AllowedIPs = 0.0.0.0/0, ::/0` that is everything, while a
split tunnel leaves blocked apps able to reach the addresses it doesn't carry. See
[appblock.go](tunnel/tools/libwg-go/appblock.go) and `applyAppRouting` in
[GoBackend.java](tunnel/src/main/java/org/amnezia/awg/backend/GoBackend.java).

Blocking when no tunnel is connected uses Android's VPN too: with no tunnel up, the app keeps a VPN connection
named "Internet blocked until a tunnel connects" whose interface takes every route (minus the local ranges when
local network is allowed) and is never read, so the packets go nowhere. It covers every app but SZ Tunnel, or only
the chosen apps. A tunnel's interface replaces it before it closes, and it replaces a tunnel's interface before
that one closes, so nothing connects directly in between. It comes up when the app starts (including at boot)
only if VPN permission was already granted; turning the option on asks for it.

The per-tunnel "Applications" lists in imported configs are ignored: the Apps screen decides.
App routing applies to the userspace backend, which is what non-rooted phones use.

## Building

```
git clone --recurse-submodules https://github.com/casimir-engineering/sz-tunnel
cd sz-tunnel
./gradlew :ui:assembleDebug
```

macOS needs [flock(1)](https://github.com/discoteq/flock) (`brew install flock`).

The application id is `com.intuition.sztunnel` (`szTunnelApplicationId` in `gradle.properties`), so it installs
next to AmneziaWG without replacing it.

## License

Apache License 2.0, like the upstream project. See [COPYING](COPYING).

## Keeping the tunnel running

While the app runs it shows a permanent notification: **Connected to …** or **Not connected**, with **Connect** /
**Disconnect** (the last tunnel you used) and **Close app**. The notification keeps the tunnel alive when the app is
swiped away from recent apps. **Close app** disconnects, removes the notification and ends the app, including
"block internet when no tunnel is connected", until the app is opened again.

The first time the app opens it asks Android to let it run in the background. Settings has the same switch under
**Keep running in the background**, plus **Autostart** on Xiaomi phones and a shortcut to Android's **Always-on VPN**,
which brings the tunnel back after a restart.
