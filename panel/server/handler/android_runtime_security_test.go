package handler

import (
	"testing"
)

func TestAndroidArchiveTargetPathRejectsTraversal(t *testing.T) {
	base := t.TempDir()
	if _, err := androidArchiveTargetPath(base, "../escape.txt"); err == nil {
		t.Fatal("expected traversal path to be rejected")
	}
	if _, err := androidArchiveTargetPath(base, "..\\escape.txt"); err == nil {
		t.Fatal("expected backslash traversal to be rejected")
	}
}

func TestAndroidArchiveTargetPathAcceptsInsidePath(t *testing.T) {
	base := t.TempDir()
	got, err := androidArchiveTargetPath(base, "sub/dir/file.txt")
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if got == base {
		t.Fatalf("expected nested path, got root %q", got)
	}
}

// 契约（与上游对齐）：http 与 https 都允许——局域网镜像站、本机文件服务、测试用的回环服务
// 都是 http；仍然拒绝非下载协议。
func TestValidateAndroidRuntimeDownloadURLRejectsNonHTTPSchemes(t *testing.T) {
	for _, raw := range []string{"file:///etc/passwd", "ftp://example.com/pkg.tar.gz", "data:text/plain,x", "gopher://example.com/1"} {
		if err := validateAndroidRuntimeDownloadURL(raw); err == nil {
			t.Fatalf("expected %q to be rejected", raw)
		}
	}
}

func TestValidateAndroidRuntimeDownloadURLAcceptsHTTPAndLoopback(t *testing.T) {
	// 上游测试用 httptest(127.0.0.1) 提供下载源，本机镜像也可能监听局域网私网地址。
	for _, raw := range []string{
		"http://example.com/pkg.tar.gz",
		"https://example.com/pkg.tar.gz",
		"http://127.0.0.1:8080/pkg.tar.gz",
		"http://localhost:8080/pkg.tar.gz",
		"http://192.168.1.10/pkg.tar.gz",
		"http://10.0.0.5/pkg.tar.gz",
	} {
		if err := validateAndroidRuntimeDownloadURL(raw); err != nil {
			t.Fatalf("expected %q to be accepted, got %v", raw, err)
		}
	}
}

// 仍然拦住云元数据服务与「本机任意网卡」这类地址：它们是 SSRF 最典型的落点。
func TestValidateAndroidRuntimeDownloadURLRejectsLinkLocalAndUnspecified(t *testing.T) {
	for _, raw := range []string{
		"http://169.254.169.254/latest/meta-data/",
		"http://0.0.0.0/pkg.tar.gz",
		"http://[fe80::1]/pkg.tar.gz",
	} {
		if err := validateAndroidRuntimeDownloadURL(raw); err == nil {
			t.Fatalf("expected %q to be rejected", raw)
		}
	}
}
