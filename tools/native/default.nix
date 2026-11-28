# Native (aarch64) stand-ins for otatools' x86 binaries, for steps/sign-native.sh.
# Every tool here is only used after a self-test against that build's own x86 tool
# gave byte-identical output (tools/native-selftest.sh); otherwise the x86 one runs.
{ pkgs, avbrootPkgs }:
let
  # x86 compilers make plain `char` signed, ARM unsigned; mke2fs records that in the
  # superblock (s_flags signed/unsigned directory hash, 2026-11-26) → same images as
  # the x86 tools only with -fsigned-char
  # libselinux in e2fsdroid loads file_contexts.bin compiled by AOSP's own PCRE2
  # (serialized regexes) and refuses any other PCRE2 version: Android 17 = 10.46
  # (2026-11-26: nixpkgs' 10.49 → "Regex version mismatch"). A tree with another
  # version fails the self-test and the x86 tools stay.
  pcre2Aosp = pkgs.pcre2.overrideAttrs (o: rec {
    version = "10.46";
    src = pkgs.fetchurl {
      url = "https://github.com/PCRE2Project/pcre2/releases/download/pcre2-${version}/pcre2-${version}.tar.bz2";
      hash = "sha256-FfvFq6a+7gsXrssEYCrjlDI5OroevY45t8q/fbiDKZ8=";
    };
    patches = [ ];
  });
  androidToolsSignedChar = (pkgs.android-tools.override { pcre2 = pcre2Aosp; }).overrideAttrs (o: {
    pname = "android-tools-signed-char";
    env = (o.env or { }) // { NIX_CFLAGS_COMPILE = "-fsigned-char"; };
  });
  e2fsprogsSignedChar = pkgs.e2fsprogs.overrideAttrs (o: {
    pname = "e2fsprogs-signed-char";
    env = (o.env or { }) // { NIX_CFLAGS_COMPILE = "-fsigned-char"; };
  });
  # soong_zip / merge_zips / zip2zip: plain Go from build/soong (+ blueprint's
  # pathtools); revisions = LineageOS 24.0 build 17's manifest. Newer trees are
  # covered by the self-test (the zip code rarely changes).
  soongSrc = pkgs.fetchFromGitHub {
    owner = "LineageOS"; repo = "android_build_soong";
    rev = "9e72ec23b268f6f32465968f541fe71495307a10";
    hash = "sha256-x1fARl22xkenXQTXt09aoqeHgY52zbHmcxzHmB1m1G8=";
  };
  blueprintSrc = pkgs.fetchgit {
    url = "https://android.googlesource.com/platform/build/blueprint";
    rev = "7f2058de8155b05ea3c3f8317d33bfe732cacf8b";
    hash = "sha256-NgJfUOpybsBLGeArDPXxsJZj8DXecrMSoLdTEWT+h+8=";
  };
  soongZipTools = pkgs.stdenv.mkDerivation {
    pname = "soong-zip-tools"; version = "lineage-24.0";
    dontUnpack = true;
    nativeBuildInputs = [ pkgs.go_1_25 ];
    buildPhase = ''
      mkdir -p build stub/pogreb stub/starlark stub/protobuf
      cp -r ${soongSrc} build/soong; cp -r ${blueprintSrc} build/blueprint; chmod -R u+w build
      echo 'module github.com/akrylysov/pogreb' > stub/pogreb/go.mod
      echo 'module go.starlark.net' > stub/starlark/go.mod
      echo 'module google.golang.org/protobuf' > stub/protobuf/go.mod
      cat > go.work <<EOF
      go 1.23
      use (
        ./build/soong
        ./build/blueprint
      )
      replace github.com/google/blueprint v0.0.0 => ./build/blueprint
      replace google.golang.org/protobuf v0.0.0 => ./stub/protobuf
      replace github.com/akrylysov/pogreb v0.10.0 => ./stub/pogreb
      replace go.starlark.net v0.0.0 => ./stub/starlark
      EOF
      export GOWORK=$PWD/go.work GOFLAGS=-trimpath GOTOOLCHAIN=local CGO_ENABLED=0 \
        GOPROXY=off GOCACHE=$TMPDIR/gocache GOPATH=$TMPDIR/gopath
      cd build/soong
      go build -o $TMPDIR/out/soong_zip ./zip/cmd
      go build -o $TMPDIR/out/merge_zips ./cmd/merge_zips
      go build -o $TMPDIR/out/zip2zip ./cmd/zip2zip
    '';
    installPhase = "mkdir -p $out/bin && cp $TMPDIR/out/* $out/bin/";
  };
  avbroot = avbrootPkgs.avbroot;
  # fec stand-in: avbtool runs `fec --encode --roots N <image> <out>` for every
  # partition (run 7: 548 s of 600 in the signing step, under QEMU). avbroot's
  # `fec generate` writes AOSP's own fec file format — byte-identical (checked on
  # vendor_dlkm, roots 2 + 4; native-selftest.py checks every run), ~20× faster.
  # Every other mode (avbtool: --print-fec-size) → the original x86 fec.
  fecShim = pkgs.writeShellScript "fec" ''
    if [ "$#" = 5 ] && [ "$1" = --encode ] && [ "$2" = --roots ]; then
      in=$4
      # AOSP's fec expands Android sparse images itself (same FEC as for the raw
      # image, checked on system_ext); avbroot reads raw only → expand first
      if [ "$(${pkgs.coreutils}/bin/head -c 4 "$in" | ${pkgs.coreutils}/bin/od -An -tx1 | ${pkgs.coreutils}/bin/tr -d ' ')" = 3aff26ed ]; then
        raw=$(${pkgs.coreutils}/bin/mktemp "''${TMPDIR:-/tmp}/fec-raw.XXXXXX")
        trap '${pkgs.coreutils}/bin/rm -f "$raw"' EXIT
        ${androidToolsSignedChar}/bin/simg2img "$in" "$raw" || exit 1
        in=$raw
      fi
      ${avbroot}/bin/avbroot fec generate --log-level warn -p "$3" -i "$in" -f "$5"
      exit
    fi
    exec "''${FEC_X86:-/work/otatools/xbin/fec}" "$@"
  '';
in
pkgs.runCommand "sign-native-tools" { } ''
  mkdir -p $out/bin
  ln -s ${androidToolsSignedChar}/bin/e2fsdroid $out/bin/e2fsdroid
  ln -s ${e2fsprogsSignedChar.bin or e2fsprogsSignedChar}/bin/resize2fs $out/bin/resize2fs
  ln -s ${e2fsprogsSignedChar.bin or e2fsprogsSignedChar}/bin/debugfs $out/bin/debugfs_static
  for t in soong_zip merge_zips zip2zip; do ln -s ${soongZipTools}/bin/$t $out/bin/$t; done
  ln -s ${avbroot}/bin/avbroot $out/bin/avbroot
  ln -s ${fecShim} $out/bin/fec
  ln -s ${pkgs.payload-dumper-go}/bin/payload-dumper-go $out/bin/payload-dumper-go
''
