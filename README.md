# sandbox

NixOS throwaway VMs for VMware Fusion on Apple Silicon, plus a Babashka CLI
(`sandbox`) to build, clone, snapshot, and rebuild them.

The idea: one immutable base VM, full clones for each piece of work, snapshots
for cheap rollback. The guest is impermanent — `/` is tmpfs, only `/persist`
survives reboots — so a `clean` snapshot taken right after first boot is a
genuine clean slate.

## Layout

```
flake.nix              # Inputs, outputs, lib helpers (mkSandboxSystem, mkSandboxImage)
modules/guest.nix      # NixOS module for the VM (impermanence, openssh, vmware-tools)
modules/home.nix       # home-manager module for the host (ssh aliases, completion)
cli/                   # The `sandbox` Babashka CLI and its zsh completion
```

## Quickstart

On a Mac with VMware Fusion installed:

```sh
# Install the CLI temporarily.
nix run github:jcf/sandbox -- --help

# Or pin it in home-manager (see "Using from home-manager" below).
```

Then:

```sh
# Build the base image, convert to VMDK, register as nixos-sandbox-base.
sandbox init

# Clone the base into a working VM called foo, boot it, take a 'clean' snapshot.
sandbox clone foo

# SSH in (or `ssh sandbox-foo` if you've wired up the home module).
sandbox ssh foo

# Rebuild the running VM with the current flake.
sandbox rebuild foo

# Roll back to the clean snapshot.
sandbox rollback foo clean

# Destroy the VM and prune its known_hosts entry.
sandbox destroy foo
```

`sandbox` without arguments lists every command.

## How the pieces fit

### `sandbox init`

1. `nix build $SANDBOX_FLAKE#packages.aarch64-linux.sandbox-image` —
   produces a raw EFI disk image from `nixosConfigurations.sandbox`.
2. `qemu-img convert -O vmdk` — wraps the raw image so VMware can read it.
3. Writes a `.vmx` with EFI, vmxnet3 NIC, HGFS disabled by default.
4. Registers the bundle as `nixos-sandbox-base` in `~/Virtual Machines.localized/`.

### `sandbox clone <name>`

`vmrun clone … full` makes a full copy of the base. The MAC is regenerated,
so DHCP hands out a fresh IP. Once SSH responds, a snapshot called `clean`
is taken so you can always get back to a freshly-cloned state.

### `sandbox rebuild <name>`

`nixos-rebuild switch --flake $SANDBOX_FLAKE#sandbox --target-host
$SANDBOX_USER@sandbox-<name> --sudo`. Targets the `sandbox-*` SSH alias (from
the home module) so dynamic IPs and host-key churn are handled by
`ProxyCommand` + `accept-new` on a dedicated `known_hosts_sandbox` file.

### Persistence

The guest uses [impermanence](https://github.com/nix-community/impermanence).
`/` is a 4G tmpfs; `/persist` is the ext4 partition that survives reboots.
Anything not explicitly listed in `environment.persistence."/persist"` is
gone on the next boot — that's the point.

The sshd host key lives at `/persist/etc/ssh/ssh_host_ed25519_key` and is
generated on first boot by `sshd-keygen.service`. The user's `~/.ssh` and
`~/src` are persisted; everything else in `$HOME` is volatile.

## Configuration

`modules/guest.nix` exposes:

| Option                    | Default          | Notes                                    |
| ------------------------- | ---------------- | ---------------------------------------- |
| `sandbox.username`        | _(required)_     | Primary user account (uid 1000, wheel)   |
| `sandbox.authorizedKeys`  | `[]`             | SSH public keys for the user             |
| `sandbox.hostName`        | `"sandbox"`      | Guest hostname                           |
| `sandbox.timeZone`        | `"Europe/London"`|                                          |
| `sandbox.extraPackages`   | `[]`             | Extra system packages                    |

`flake.nix` provides a default `nixosConfigurations.sandbox` (and therefore
`packages.aarch64-linux.sandbox-image`) using the values at the top of
`flake.nix`. To customise without forking, build from your own flake:

```nix
{
  inputs.sandbox.url = "github:jcf/sandbox";

  outputs = { self, sandbox, ... }: {
    nixosConfigurations.sandbox = sandbox.lib.mkSandboxSystem {
      username = "alice";
      authorizedKeys = [ "ssh-ed25519 AAAA… alice" ];
      extraModules = [ ./extra.nix ];
    };

    packages.aarch64-linux.sandbox-image = sandbox.lib.mkSandboxImage {
      username = "alice";
      authorizedKeys = [ "ssh-ed25519 AAAA… alice" ];
    };
  };
}
```

Then point the CLI at your flake:

```sh
export SANDBOX_FLAKE=/path/to/your/flake
sandbox init
```

## Using from home-manager

```nix
{ inputs, ... }: {
  imports = [ inputs.sandbox.homeManagerModules.sandbox ];

  programs.sandbox = {
    enable = true;
    user   = "jcf";
    # Optional: pin the CLI to a specific flake for init/rebuild.
    flake  = "/Users/jcf/code/sandbox";
  };
}
```

This adds the `sandbox` CLI to `$PATH`, drops in a `Host sandbox-*` SSH
block with `ProxyCommand` for dynamic-IP resolution, and surfaces VM host
keys to zsh `ssh`/`scp` tab-completion.

## Environment variables

| Variable         | Default                                         | Used by                |
| ---------------- | ----------------------------------------------- | ---------------------- |
| `SANDBOX_FLAKE`  | The flake the CLI was built from (or `$PWD`)    | `init`, `rebuild`      |
| `SANDBOX_USER`   | `$USER`                                         | `ssh`, `clone`, `rebuild` |

The home-manager module sets both based on `programs.sandbox.user` and
`programs.sandbox.flake`.

## Networking

- **NAT (default)** — VMs get an IP on `vmnet8`, accessible from the host
  only. `vm-ip` resolves via VMware Tools first, falling back to the dhcpd
  lease file at `/var/db/vmware/vmnet-dhcpd-vmnet8.leases`.
- **Bridged** — `sandbox clone foo --bridge` puts the VM on the LAN with its
  own DHCP lease.
- **Custom vmnet** — `--vmnet vmnet2` for VLAN bridging via a host-only
  network you've defined in VMware's network preferences.

## Shared folders

```sh
# Mount a host directory read-only inside the VM at /mnt/hgfs/<name>.
sandbox share foo ~/code/some-project

# Remove a single folder, or unshare everything:
sandbox unshare foo ~/code/some-project
sandbox unshare foo
```

HGFS is disabled by default and only enabled when you `share` something —
the `/mnt/hgfs` mount is a systemd automount, so it doesn't fail activation
when no folders are attached.

## Development

```sh
nix develop                    # babashka + nixos-rebuild + qemu
nix build .#sandbox            # build the CLI for your system
nix build .#sandbox-image      # build the disk image (aarch64-linux only)
nix flake check
```

The CLI is a single Babashka script (`cli/sandbox.bb`). Iterating is fast:
edit the script, run it directly with `bb cli/sandbox.bb …` — no rebuild
needed during development.
