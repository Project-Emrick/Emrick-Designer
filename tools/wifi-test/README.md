# Wi-Fi programming test tools

Desk and load testing for Wi-Fi programming without opening Designer's window.

## Run the programming server (and optionally the broadcast)

`ProgrammingServerHarness` (in `src/test/java`) runs Designer's real server code (`GetHandler`, one thread
per request, backlog 250) for an exported `.pkt`. With `--transmitter` it also sends the programming
broadcast through the transmitter and resends it like Designer does. Quote values with spaces in single quotes:

```
gradlew programmingHarness --args="--pkt 'C:/shows/show.pkt' --bind 127.0.0.1 --port 9000"
```

To program real units, put the Wi-Fi password in an environment variable (never on the command line):

```
$env:EMRICK_WIFI_PASSWORD = "..."
gradlew programmingHarness --args="--pkt show.pkt --transmitter COM13 --address 192.168.1.39 --ssid 'Emrick Wireless' --expect 222"
```

See the class comment for every option.

## Fake units

`fake_units.py` (Python 3, standard library only) behaves like receiver units: same request bytes, same
timeouts (`--profile today` or `new`), same parsing, and checks each show against the `.pkt`.

```
python fake_units.py single --port 9000 --id 222 --pkt show.pkt
python fake_units.py load   --port 9000 --pkt show.pkt --units 150 --profile new
python fake_units.py load   ... --stagger 20x500 --join-ms 500-6000 --read-rate 20000
python fake_units.py load   ... --abort-fraction 0.2 --idle-connections 40
```

Note: the server counts a unit as done once it has sent the reply, so a unit that fails to parse it
still shows as programmed in Designer. Check `fake_units.py`'s report, not only the server's count.

## Real unit test (run before every release)

`hil_test.py` programs one real receiver through the transmitter in six scenarios (normal, slow reply,
reply in pieces, download cut off, server started late, wrong password). It reads the unit's serial output
with `debug on`, checks every step and its timing, and asks the unit (`info`) what it stored. It needs
pyserial (PlatformIO's Python has it) and a `.pkt` that contains the unit's ID. No windows open.

```
$env:EMRICK_WIFI_PASSWORD = "..."     # leave unset for an open network
python tools/wifi-test/hil_test.py --unit COM3 --transmitter COM13 --address 192.168.1.39 `
    --ssid "Emrick Wireless" --pkt "C:/shows/show.pkt"
python tools/wifi-test/hil_test.py ... --only normal,cut --repeat 20      # soak test
```

It prints PASS/FAIL per scenario with join, connect, first-byte and download times; logs go to
`build/hil`. Close Designer's Developer Mode and serial monitors on those ports first. The
`wrong-password` scenario is only a real wrong-password test on a WPA2 network; on an open network
the unit fails the join the same way (no network found).
