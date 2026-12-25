# WebViewUpgrade, copied

From [JonaNorman/WebViewUpgrade](https://github.com/JonaNorman/WebViewUpgrade)
at commit `5a5a7d1`, Apache-2.0 (see `LICENSE`). The release on Maven (0.1.0)
can't give a WebView loaded from a file its own page process.

Left out: `WebViewUpgrade`, `source/`, `UpgradeCallback` and the `util` classes
only they use. The stub services are declared in this plugin's manifest.

Changed:

- `WebViewReplace.replace(Context, PackageInfo)` hooks nothing but the update
  service, as in 0.1.0. An installed WebView then keeps its isolated page
  process instead of the stubs, which run as the app itself.
- `ActivityManagerHook` also redirects `bindService`. Android 8 and 9 have no
  other call, so the page process came from the system WebView and crashed.
- `ReflectProxy` throws what the hooked service threw. It threw a
  `ReflectException` around it, which no `catch (SecurityException)` matched.
