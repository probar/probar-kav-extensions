# Probar Kav extensions

Extensions for [Kav](https://kavapp.link), the open-source transit app. Made and published by me, not by Kav.

[![Add to Kav](add-to-kav.svg)](https://kavapp.link/add-source?github=probar/probar-kav-extensions)

To add this source by hand: in Kav open Settings, Extensions, Sources, the plus, and enter `probar/probar-kav-extensions`. Its
extensions come in off: switch on the ones you want. They need Kav 5.2 or newer.

## What is here

| Extension | What it does |
|---|---|
| Safer bus | Some of the buses in Israel stop suddenly. This has been a source of many accidents. This extension adds a red X sign to such buses, and adds a green V sign to the safer buses. |

Problems with these extensions go to this repository's issues, not to Kav.

## For developers

Each extension is a folder under `extensions/`: its `manifest.json` and its Kotlin or Java under `src/`. The kit's
`kavx` ([kav-extension-kit](https://github.com/ImNoammm/kav-extension-kit)) builds them all into one bundle (`.kavb`),
and each GitHub Release of this repository carries it. Kav reads the latest release's bundle.

```
kavx check extensions/safer-bus          builds one extension and checks it the way Kav does
kavx bundle . --out probar-kav-extensions.kavb  builds the bundle of all of them
```

### Adding an extension

Add its folder under `extensions/`, with a `name` in its manifest that no other extension here has, and a row in the
table above.

### Releasing

Raise `release` and `version` in the manifest of each extension that changed, commit, then tag and push
(`git tag v2 && git push origin v2`). `.github/workflows/release.yml` builds the bundle and attaches it to a release
for the tag. By hand: `kavx bundle . --out probar-kav-extensions.kavb`, then `gh release create v2 probar-kav-extensions.kavb`.

## License

GPL-3.0. See [LICENSE](LICENSE).
