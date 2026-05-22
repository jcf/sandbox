{
  description = "NixOS sandbox VMs for VMware Fusion on Apple Silicon";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-25.05";
    impermanence.url = "github:nix-community/impermanence";
  };

  outputs = {
    self,
    nixpkgs,
    impermanence,
  }: let
    systems = ["aarch64-darwin" "x86_64-darwin" "aarch64-linux" "x86_64-linux"];
    forAllSystems = nixpkgs.lib.genAttrs systems;

    # Default configuration for `nixosConfigurations.sandbox` and the
    # `.#sandbox-image` package. Edit these for personal use, or pass your
    # own values via `lib.mkSandboxSystem` from another flake.
    defaults = {
      username = "jcf";
      authorizedKeys = [
        # 1Password
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIJCFqBB/awADSj49zwaFnni4O1KHedQTax4b/8RyvMfX"
        # Yubikey PGP
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIPir9ai2urawGtZ/7fwWZlAtpew5CqQnNBOkhQh55788"
      ];
    };

    mkSandboxSystem = {
      system ? "aarch64-linux",
      username,
      authorizedKeys,
      extraModules ? [],
    }:
      nixpkgs.lib.nixosSystem {
        inherit system;
        modules =
          [
            impermanence.nixosModules.impermanence
            self.nixosModules.sandbox
            {sandbox = {inherit username authorizedKeys;};}
          ]
          ++ extraModules;
      };

    mkSandboxImage = args: let
      nixos = mkSandboxSystem args;
    in
      import (nixpkgs + "/nixos/lib/make-disk-image.nix") {
        inherit (nixos) config pkgs;
        inherit (nixpkgs) lib;
        format = "raw";
        diskSize = "auto";
        additionalSpace = "4096M";
        partitionTableType = "efi";
      };
  in {
    nixosModules.sandbox = ./modules/guest.nix;

    homeManagerModules.sandbox = {pkgs, ...}: {
      imports = [./modules/home.nix];
      programs.sandbox.package = nixpkgs.lib.mkDefault self.packages.${pkgs.system}.sandbox;
    };

    lib = {
      inherit mkSandboxSystem mkSandboxImage;
    };

    nixosConfigurations.sandbox = mkSandboxSystem defaults;

    packages = forAllSystems (system: let
      pkgs = nixpkgs.legacyPackages.${system};
    in
      {
        sandbox = pkgs.callPackage ./cli {defaultFlake = "${self}";};
        default = self.packages.${system}.sandbox;
      }
      // nixpkgs.lib.optionalAttrs (system == "aarch64-linux") {
        sandbox-image = mkSandboxImage defaults;
      });

    devShells = forAllSystems (system: let
      pkgs = nixpkgs.legacyPackages.${system};
    in {
      default = pkgs.mkShell {
        packages = with pkgs; [babashka nixos-rebuild qemu];
      };
    });

    formatter = forAllSystems (system: nixpkgs.legacyPackages.${system}.alejandra);
  };
}
