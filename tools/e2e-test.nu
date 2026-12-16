#!/usr/bin/env nu

# Run inside the integration shell, from a host on the device farm's devfa network:
#   nix develop .#integration --command nu tools/e2e-test.nu

use ./integration/util.nu [port-in-use]
use ./integration/servers.nu *

def devfa-host [] {
    let devfa = (sys net | where name == "devfa0" | get -o 0.ip | default [] | where protocol == "ipv4")
    if ($devfa | is-not-empty) { return $devfa.0.address }
    if ($env.CI? | is-not-empty) { error make { msg: "no devfa0 interface; run e2e jobs on a device* runner" } }
    "ai.incus.devfa"
}

def main [
    --grid: string = "http://device-farm.incus.proxy:4444"
    --host: string
    --port: int = 18000
    --device: string = ""
    --apk: string
] {
    let host = ($host | default (devfa-host))
    ensure-music
    if (port-in-use $port) { error make { msg: $"port ($port) is already in use; stop the leftover server and retry" } }

    let work = (^mktemp -d | str trim)
    mut nav = -1
    let outcome = (try {
        print $"starting navidrome on ($host):($port)"
        $nav = (start-navidrome $work --address 0.0.0.0 --port $port)
        prepare-fixtures { base: $"http://127.0.0.1:($port)/", user: "admin", pass: "password" }

        if $apk == null {
            ^gradle ":app:assembleNightly" --no-configuration-cache --console=plain
        }
        let apk = ($apk | default "app/build/outputs/apk/nightly/app-nightly.apk")

        print "running e2e tests"
        (^gradle :e2e:test --no-configuration-cache --console=plain
            $"-Pe2eGridUrl=($grid)" $"-Pe2eApk=($apk | path expand)" $"-Pe2eServerUrl=http://($host):($port)/" $"-Pe2eDevice=($device)")
        $env.LAST_EXIT_CODE
    } catch {|e|
        print $"error: ($e.msg)"
        ($env.LAST_EXIT_CODE? | default 1)
    })

    let nav = $nav
    if $nav >= 0 { do -i { job kill $nav } }
    rm -rf $work
    exit $outcome
}
