{
  config,
  lib,
  pkgs,
  ...
}: let
  cfg = config.programs.sandbox;
in {
  options.programs.sandbox = {
    enable = lib.mkEnableOption "sandbox VM tooling (VMware Fusion)";

    user = lib.mkOption {
      type = lib.types.str;
      description = "Default user for SSH access to sandbox VMs.";
    };

    flake = lib.mkOption {
      type = lib.types.nullOr lib.types.str;
      default = null;
      description = ''
        Flake reference for `sandbox init` and `sandbox rebuild`. If unset,
        the CLI falls back to its built-in default (the flake it was built
        from).
      '';
    };

    package = lib.mkOption {
      type = lib.types.package;
      description = "The sandbox CLI package.";
    };
  };

  config = lib.mkIf cfg.enable {
    home.packages = [cfg.package];

    home.sessionVariables =
      {SANDBOX_USER = cfg.user;}
      // lib.optionalAttrs (cfg.flake != null) {SANDBOX_FLAKE = cfg.flake;};

    programs.ssh.matchBlocks."sandbox-*" = {
      user = cfg.user;
      extraOptions = {
        ProxyCommand = "sandbox proxy %h %p";
        StrictHostKeyChecking = "accept-new";
        UserKnownHostsFile = "~/.ssh/known_hosts_sandbox";
      };
    };

    # Surface sandbox VM host keys to ssh/scp/rsync tab-completion. The default
    # zsh hosts source only reads ~/.ssh/known_hosts; we override it to also
    # read the sandbox-only file written by accept-new.
    programs.zsh.initContent = lib.mkIf config.programs.zsh.enable (lib.mkAfter ''
      zstyle -e ':completion:*:hosts' hosts 'reply=(
        ''${=''${=''${=''${''${(f)"$(cat {/etc/ssh/ssh_,~/.ssh/}known_hosts(|2)(N) ~/.ssh/known_hosts_sandbox(N) 2> /dev/null)"}%%[#| ]*}//\]:[0-9]*/ }//,/ }//\[/ }
        ''${=''${(f)"$(cat /etc/hosts(|)(N) <<(ypcat hosts 2> /dev/null))"}%%(\#''${_etc_host_ignores:+|''${(j:|:)~_etc_host_ignores}})*}
        ''${=''${''${''${''${(@M)''${(f)"$(cat ~/.ssh/config 2> /dev/null)"}:#Host *}#Host }:#*\**}:#*\?*}}
      )'
    '');
  };
}
