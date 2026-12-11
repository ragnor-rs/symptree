# Wire-contract fixtures

The pieces of symptree share no code, only HTTP contracts, and every client
mirrors `core`'s DTOs by hand. The files here are what `core` actually emits,
kept as golden JSON so that a change to the wire breaks a build rather than
production.

## `ingress/outcomes/`

One file per outcome variant of `POST /api/v1/clinics/{slug}/bot/ingress`,
named `<Variant>.json`. Each file is a complete response envelope:

```json
{
    "lang": "ru",
    "outcomes": [ { "type": "<Variant>", ... } ]
}
```

A file's `outcomes` list holds only that variant, once per shape worth decoding:
every enum token the variant carries, and each optional field both set and at
its default. `core` encodes defaults, so a field at its default is still on the
wire, as `null` or `[]`; no key is ever omitted. Timestamps are epoch
milliseconds, and the files use LF line endings (`.gitattributes`).

## `clinic-profile/`

What `GET /api/v1/clinics/{slug}/profile` returns (issue #18), the public
profile a per-clinic app build configures itself from. One file per shape:
`branded.json` sets every branding field, `unbranded.json` leaves every one at
its default (`null`). Same encoding rules as above.

## Who writes them

`core`'s `IngressContractFixturesTest` (and `ClinicProfileContractFixturesTest`
for `clinic-profile/`) encodes a sample of every variant with the
server's own serializer and compares it with the committed file. When they
differ it rewrites the file (and deletes a fixture whose variant is gone) and
**fails**. The fixtures are never edited by hand:

```bash
./gradlew :core:test --tests '*IngressContractFixturesTest'   # fails once, rewrites
git diff contracts/                                            # review the wire change
```

Commit the regenerated fixtures together with the client changes they force.

## Who reads them

Every client decodes every file in its own tests, into its own mirrored types:

| Client | Test |
|---|---|
| `messaging` | `port/IngressContractFixturesTest` |

A new client (the Go MCP gateway, the KMP app) adds its own decode test over
this directory and a row to the table. A decode test should be strict: reject
unknown fields, and compare the re-encoded value with the file, so that a field
`core` adds, removes or renames is caught even where the client would tolerate
it at runtime.
