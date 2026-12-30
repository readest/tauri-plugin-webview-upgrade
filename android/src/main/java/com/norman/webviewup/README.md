# WebViewUpgrade, copied

From [JonaNorman/WebViewUpgrade](https://github.com/JonaNorman/WebViewUpgrade)
at commit `5a5a7d1`, Apache-2.0 (see `LICENSE`). The release on Maven (0.1.0)
can't give a WebView loaded from a file its own page process, which Android 15
and newer always ask for.

Left out: `WebViewUpgrade`, `source/`, `UpgradeCallback` and the `util` classes
only they use. The stub services are declared in this plugin's manifest.

Changed:

- `WebViewReplace.replace(Context, PackageInfo)` hooks nothing but the update
  service, as in 0.1.0.
- `WebViewUpdateServiceHook` turns multi-process mode off, as in 0.1.0, so pages
  are drawn in the app's process. A Huawei phone refused to start the page
  process of an installed WebView, and the page stayed white. Android 15 and
  newer don't ask and always start one: the stubs are for a WebView loaded from
  a file there.
- `ActivityManagerHook` also redirects `bindService`. Android 8 and 9 have no
  other call, so the page process came from the system WebView and crashed.
- `ReflectProxy` throws what the hooked service threw. It threw a
  `ReflectException` around it, which no `catch (SecurityException)` matched.
