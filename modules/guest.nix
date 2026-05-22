{
  config,
  lib,
  pkgs,
  ...
}: let
  cfg = config.sandbox;
in {
  options.sandbox = {
    username = lib.mkOption {
      type = lib.types.str;
      description = "Primary user account inside the VM.";
    };

    authorizedKeys = lib.mkOption {
      type = lib.types.listOf lib.types.str;
      default = [];
      description = "SSH public keys authorised to log in as the primary user.";
    };

    hostName = lib.mkOption {
      type = lib.types.str;
      default = "sandbox";
      description = "Network hostname for the guest.";
    };

    timeZone = lib.mkOption {
      type = lib.types.str;
      default = "Europe/London";
      description = "Time zone for the guest.";
    };

    extraPackages = lib.mkOption {
      type = lib.types.listOf lib.types.package;
      default = [];
      description = "Additional packages installed system-wide in the guest.";
    };
  };

  config = {
    system.stateVersion = "25.05";
    nixpkgs.hostPlatform = lib.mkDefault "aarch64-linux";

    virtualisation.vmware.guest = {
      enable = true;
      headless = true;
    };

    boot = {
      loader = {
        systemd-boot.enable = true;
        efi.canTouchEfiVariables = true;
      };

      initrd.availableKernelModules = [
        "nvme"
        "xhci_pci"
        "sr_mod"
        "usbhid"
      ];
    };

    fileSystems."/" = lib.mkForce {
      device = "tmpfs";
      fsType = "tmpfs";
      options = ["defaults" "size=4G" "mode=755"];
    };

    fileSystems."/boot" = {
      device = "/dev/disk/by-label/ESP";
      fsType = "vfat";
      options = ["fmask=0077" "dmask=0077"];
    };

    fileSystems."/persist" = {
      device = "/dev/disk/by-label/nixos";
      fsType = "ext4";
      neededForBoot = true;
    };

    # Lazy mount via systemd automount: only attempts to mount on first
    # filesystem access, so failures from absent shared folders don't fail
    # activation. `sandbox share` enables HGFS and adds folders; first access
    # to /mnt/hgfs/<folder> after that triggers the actual mount.
    fileSystems."/mnt/hgfs" = {
      device = ".host:/";
      fsType = "fuse./run/current-system/sw/bin/vmhgfs-fuse";
      options = [
        "umask=22"
        "uid=1000"
        "gid=1000"
        "allow_other"
        "auto_unmount"
        "defaults"
        "nofail"
        "noauto"
        "x-systemd.automount"
      ];
    };

    environment.persistence."/persist" = {
      hideMounts = true;

      files = [
        "/etc/machine-id"
      ];

      directories = [
        "/nix"
        "/var/lib/nixos"
        "/var/lib/systemd/timers"
        "/var/lib/vmware"
      ];

      users.${cfg.username} = {
        directories = [
          "src"
          ".ssh"
        ];
      };
    };

    # sshd reads its host key directly from /persist instead of through an
    # impermanence symlink in /etc/ssh. sshd-keygen.service generates it on
    # first boot if missing, so fresh VMs self-provision.
    services.openssh = {
      enable = true;
      hostKeys = [
        {
          type = "ed25519";
          path = "/persist/etc/ssh/ssh_host_ed25519_key";
        }
      ];
      settings.AllowAgentForwarding = true;
    };

    systemd.tmpfiles.rules = [
      "d /persist/etc/ssh 0755 root root - -"
    ];

    security.sudo = {
      wheelNeedsPassword = false;
      extraConfig = ''
        Defaults lecture = never
      '';
    };

    users.mutableUsers = false;
    users.users.${cfg.username} = {
      uid = 1000;
      isNormalUser = true;
      extraGroups = ["wheel"];
      openssh.authorizedKeys.keys = cfg.authorizedKeys;
    };

    time.timeZone = cfg.timeZone;

    networking = {
      hostName = cfg.hostName;
      useDHCP = true;
      resolvconf.dnsExtensionMechanism = false;
    };

    environment.systemPackages = with pkgs;
      [
        curl
        git
        vim
      ]
      ++ cfg.extraPackages;
  };
}
