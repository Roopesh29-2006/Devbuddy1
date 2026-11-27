# Port checks for start-demo.ps1 (dot-sourced). Tested by tools\angio\test-ports.ps1.
#
# A port counts as busy when any process listens on it, on any local address (the OS's own list of
# active TCP listeners), so an app bound to 0.0.0.0 is caught too. Nothing is opened or started.

# The ports in $ports that something already listens on.
function Get-BusyPorts([int[]]$ports) {
    $listening = [System.Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners() |
            ForEach-Object { $_.Port }
    return @($ports | Where-Object { $listening -contains $_ })
}

# One plain message per busy port, with how to find the process; empty when every port is free.
function Get-BusyPortMessages([int[]]$ports, [hashtable]$what) {
    $messages = @()
    foreach ($p in (Get-BusyPorts $ports)) {
        $name = if ($what -and $what.ContainsKey($p)) { " (needed for $($what[$p]))" } else { '' }
        $messages += ("port $p is already in use$name. Find the process with: " +
                "Get-NetTCPConnection -LocalPort $p -State Listen | Select-Object OwningProcess " +
                "(then Get-Process -Id <that number>), or: netstat -ano | findstr :$p")
    }
    return $messages
}
