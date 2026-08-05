# Homebrew formula for the tcp-proxy client. See tcp-proxy-server.rb for notes.
# Self-contained tarball with a bundled Java 26 runtime — no java dependency.
class TcpProxyClient < Formula
  desc "Reverse-tunnel proxy client: dials out over mTLS, exposes a local service"
  homepage "https://github.com/Gentoro-HQ/tcp-proxy"
  license "Apache-2.0"
  version "1.0.0" # BUMP per release (the workflow rewrites the block below)

  on_macos do
    on_arm do
      url "https://github.com/Gentoro-HQ/tcp-proxy/releases/download/v1.0.0/tcp-proxy-client-1.0.0-darwin-arm64.tar.gz"
      sha256 "REPLACE_WITH_darwin_arm64_SHA256"
    end
    on_intel do
      url "https://github.com/Gentoro-HQ/tcp-proxy/releases/download/v1.0.0/tcp-proxy-client-1.0.0-darwin-amd64.tar.gz"
      sha256 "REPLACE_WITH_darwin_amd64_SHA256"
    end
  end

  on_linux do
    on_arm do
      url "https://github.com/Gentoro-HQ/tcp-proxy/releases/download/v1.0.0/tcp-proxy-client-1.0.0-linux-arm64.tar.gz"
      sha256 "REPLACE_WITH_linux_arm64_SHA256"
    end
    on_intel do
      url "https://github.com/Gentoro-HQ/tcp-proxy/releases/download/v1.0.0/tcp-proxy-client-1.0.0-linux-amd64.tar.gz"
      sha256 "REPLACE_WITH_linux_amd64_SHA256"
    end
  end

  def install
    libexec.install "jre"
    libexec.install "tcp-proxy-client.jar"
    pkgshare.install Dir["share/*"]

    # `install` MOVES, so copy the pkgshare copy rather than re-reading the
    # (now empty) staging `share/`. See tcp-proxy-server.rb.
    unless (etc/"tcp-proxy/client.yaml").exist?
      (etc/"tcp-proxy").mkpath
      cp pkgshare/"client.yaml", etc/"tcp-proxy/client.yaml"
    end

    (bin/"tcp-proxy-client").write <<~SH
      #!/bin/bash
      JAVA="#{libexec}/jre/bin/java"
      JAR="#{libexec}/tcp-proxy-client.jar"
      if [ "$#" -eq 0 ]; then
        exec "$JAVA" -jar "$JAR" "#{etc}/tcp-proxy/client.yaml"
      fi
      exec "$JAVA" -jar "$JAR" "$@"
    SH
  end

  def caveats
    <<~EOS
      Example config installed to:
        #{etc}/tcp-proxy/client.yaml

      Point it at your local service port, then run:
        tcp-proxy-client
        tcp-proxy-client /path/to/client.yaml
    EOS
  end

  test do
    assert_predicate libexec/"jre/bin/java", :executable?
    assert_match "openjdk version \"26",
      shell_output("#{libexec}/jre/bin/java -version 2>&1")
  end
end
