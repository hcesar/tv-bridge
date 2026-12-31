# Blind keyboards

One JSON file per keyboard, in the `export_keyboards` shape (one element of `keyboards`):
`name`, `app`/`package`, `rows`, `cursor`, `wrap`, `source`, `notes`, `version`, `updatedAt`.
Load with `{"cmd":"import_keyboards","keyboards":[<file contents>]}`.

A grid comes from a real screenshot taken on the TV, never from memory. `example-qwerty.json`
is only a generic example of the format; it matches no app. See "Blind keyboards" in
the README.
