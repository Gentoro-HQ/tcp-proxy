# Homebrew formula for the tcp-proxy server.
#
# This lives in the TAP repo (github.com/Gentoro-HQ/homebrew-tcp-proxy) under Formula/.
# It is kept here in the main repo as the source of truth; the release workflow
# copies it to the tap with the per-release url/sha256 values filled in.
#
# The download is a self-contained tarball that bundles a minimal Java 26 runtime
# (jlink), so there is NO java/openjdk dependency.
class TcpProxyServer < Formula
  desc "Reverse-tunnel proxy server: public mTLS edge with MCP/SSE streaming"
  homepage "https://github.com/Gentoro-HQ/tcp-proxy"
  license "Apache-2.0"
  version "1.0.0" # BUMP per release (the workflow rewrites the block below)

  # Per-platform bundles. The release workflow fills in real url + sha256.
  on_macos do
    on_arm do
      url "https://github.com/Gentoro-HQ/tcp-proxy/releases/download/v1.0.0/tcp-proxy-server-1.0.0-darwin-arm64.tar.gz"
      sha256 "REPLACE_WITH_darwin_arm64_SHA256"
    end
    on_intel do
      url "https://github.com/Gentoro-HQ/tcp-proxy/releases/download/v1.0.0/tcp-proxy-server-1.0.0-darwin-amd64.tar.gz"
      sha256 "REPLACE_WITH_darwin_amd64_SHA256"
    end
  end

  on_linux do
    on_arm do
      url "https://github.com/Gentoro-HQ/tcp-proxy/releases/download/v1.0.0/tcp-proxy-server-1.0.0-linux-arm64.tar.gz"
      sha256 "REPLACE_WITH_linux_arm64_SHA256"
    end
    on_intel do
      url "https://github.com/Gentoro-HQ/tcp-proxy/releases/download/v1.0.0/tcp-proxy-server-1.0.0-linux-amd64.tar.gz"
      sha256 "REPLACE_WITH_linux_amd64_SHA256"
    end
  end

  def install
    # Bundled runtime + jar into libexec (private), share files into pkgshare.
    libexec.install "jre"
    libexec.install "tcp-proxy-server.jar"
    pkgshare.install Dir["share/*"]

    # Seed the example config into etc without clobbering user edits on upgrade.
    # NB: `install` MOVES, so the staging `share/` is empty by now — copy the
    # pkgshare copy instead of re-reading `share/server.yaml`.
    unless (etc/"tcp-proxy/server.yaml").exist?
      (etc/"tcp-proxy").mkpath
      cp pkgshare/"server.yaml", etc/"tcp-proxy/server.yaml"
    end

    # Launcher: runs the bundled JRE. Defaults --config to the etc copy if the
    # user passes no config path.
    (bin/"tcp-proxy-server").write <<~SH
      #!/bin/bash
      JAVA="#{libexec}/jre/bin/java"
      JAR="#{libexec}/tcp-proxy-server.jar"
      if [ "$#" -eq 0 ]; then
        exec "$JAVA" -jar "$JAR" "#{etc}/tcp-proxy/server.yaml"
      fi
      exec "$JAVA" -jar "$JAR" "$@"
    SH

    # Helper to generate a development PKI into ./config/pki (or $1) in the CWD.
    # The default must match the relative paths in the shipped server.yaml
    # (config/pki/*), or the out-of-the-box run cannot find its certificates.
    (bin/"tcp-proxy-gen-certs").write <<~SH
      #!/bin/bash
      exec "#{pkgshare}/gen-dev-certs.sh" "${1:-$PWD/config/pki}"
    SH
  end

  def caveats
    <<~EOS
      Example config installed to:
        #{etc}/tcp-proxy/server.yaml

      It refers to certificates by relative path (config/pki/*), so run both
      commands below from the same working directory:

        tcp-proxy-gen-certs     # writes a development PKI to ./config/pki
        tcp-proxy-server        # uses the etc config, or pass your own path

      For a custom layout, generate elsewhere and point your own config at it:
        tcp-proxy-gen-certs /path/to/pki
        tcp-proxy-server /path/to/server.yaml
    EOS
  end

  test do
    assert_predicate libexec/"jre/bin/java", :executable?
    # Server needs a config arg; assert the launcher wires up the bundled JRE.
    assert_match "openjdk version \"26",
      shell_output("#{libexec}/jre/bin/java -version 2>&1")
  end
end
