# DroidMux API provider contract

An app can act as an API provider for DroidMux (`droidmux-setup-api "your.package"`) by exposing a **bound
service** that runs shell commands with the privileges the app has (for example through its own root/ADB access).

DroidMux is only a *client*. It never exports a service, binder or file that lets another app use a provider
through DroidMux, and it never hands Shizuku/ADB access to other apps.

## Manifest

```xml
<service android:name=".DroidMuxApiService" android:exported="true">
    <intent-filter>
        <action android:name="com.droidmux.action.API_PROVIDER" />
    </intent-filter>
</service>
```

## Protocol (android.os.Messenger)

`onBind` returns `messenger.getBinder()`.

| Direction | `what` | Data (Bundle) |
|-----------|--------|---------------|
| DroidMux -> provider | `1` EXEC | `command` (String): run it with `sh -c`; `replyTo` is set |
| provider -> DroidMux | `2` OUTPUT | `text` (String): merged stdout+stderr chunk, may be sent many times |
| provider -> DroidMux | `3` DONE | `exit` (int): exit code; the last message of a request |

DroidMux binds for each command and unbinds afterwards. The user must confirm the provider once in
`droidmux-setup-api`; commands typed in the API Shell are checked by DroidMux first (dangerous ones ask for
confirmation, changes are recorded for `droidmux-undo`), but the provider keeps full responsibility for what it runs.
