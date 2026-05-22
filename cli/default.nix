{
  lib,
  stdenv,
  makeWrapper,
  installShellFiles,
  babashka,
  nixos-rebuild,
  qemu,
  defaultFlake ? ".",
}:
stdenv.mkDerivation {
  pname = "sandbox";
  version = "0.1.0";

  src = ./.;

  nativeBuildInputs = [makeWrapper installShellFiles];

  dontBuild = true;

  installPhase = ''
    runHook preInstall

    install -Dm755 ${./sandbox.bb} $out/bin/sandbox
    wrapProgram $out/bin/sandbox \
      --prefix PATH : ${lib.makeBinPath [babashka nixos-rebuild qemu]} \
      --set-default SANDBOX_FLAKE "${defaultFlake}"

    installShellCompletion --zsh ${./_sandbox}

    runHook postInstall
  '';

  meta = {
    description = "Manage NixOS sandbox VMs in VMware Fusion";
    platforms = lib.platforms.darwin;
    mainProgram = "sandbox";
  };
}
