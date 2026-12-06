# Golden files for the Wi-Fi programming server

Each folder is one show: `show.pkt` is a cut-down packet export (a zip with one file per unit ID,
exactly as Designer writes it) and `expected/<id>.body` is the exact reply body Designer's server
sent that unit before the Wi-Fi fix. `GetHandlerGoldenTest` checks the server still sends the same
bytes, which is what the units parse.

- `iu-halftime`: IU halftime (Nov 2025 export), units 0, 222, 394 (largest) and 691 (smallest).
- `washington`: Washington, Club Combined v4 (Dec 2026 export, 646 units), units 0, 222, 591 (largest)
  and 629 (smallest). Expected bodies made with the server code from before D1 (commit 3af9aa1).

To capture a new show, add its `show.pkt` and run the tests once with the environment variable
`EMRICK_GOLDEN_UPDATE=1` on a build whose reply is known to be right, then review and commit the
new `expected` files. Never regenerate existing files to make a failing test pass.
