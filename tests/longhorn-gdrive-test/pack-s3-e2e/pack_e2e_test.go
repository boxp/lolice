// BOXP-1091 案D e2e: drive the real Longhorn backupstore (e14d5880, the commit vendored by
// longhorn-engine v1.12.2) through its S3 driver against the pack-s3 adapter, which stores
// into a local directory through `rclone rcd` (alias remote) instead of Drive.
// Spec: Obsidian Projects/longhorn-gdrive-test/spec.md §7.2-§7.4. Run with run-e2e.sh.
package backupstore_test

import (
	"bufio"
	"bytes"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/longhorn/backupstore"
	_ "github.com/longhorn/backupstore/s3"
	"github.com/longhorn/backupstore/types"
)

const (
	blockSize = int64(2 * 1024 * 1024)
	nBlocks   = 24
	volName   = "boxp1091-e2e"
	destURL   = "s3://boxp1091@us-east-1/"
)

// ---- snapshot source ----

type ops struct {
	mu    sync.Mutex
	snaps map[string][]byte
	done  chan string // backup URL or "error: ..."
	reads int
	onRead func(n int)
}

func (o *ops) HasSnapshot(id, _ string) bool { o.mu.Lock(); defer o.mu.Unlock(); _, ok := o.snaps[id]; return ok }
func (o *ops) CompareSnapshot(id, compareID, _ string, bs int64) (*types.Mappings, error) {
	o.mu.Lock()
	defer o.mu.Unlock()
	cur, prev := o.snaps[id], o.snaps[compareID]
	m := &types.Mappings{BlockSize: bs}
	for i := int64(0); i < int64(len(cur))/bs; i++ {
		if prev == nil || !bytes.Equal(cur[i*bs:(i+1)*bs], prev[i*bs:(i+1)*bs]) {
			m.Mappings = append(m.Mappings, types.Mapping{Offset: i * bs, Size: bs})
		}
	}
	return m, nil
}
func (o *ops) OpenSnapshot(_, _ string) error  { return nil }
func (o *ops) CloseSnapshot(_, _ string) error { return nil }
func (o *ops) ReadSnapshot(id, _ string, start int64, data []byte) error {
	o.mu.Lock()
	copy(data, o.snaps[id][start:start+int64(len(data))])
	o.reads++
	n, cb := o.reads, o.onRead
	o.mu.Unlock()
	if cb != nil {
		cb(n)
	}
	return nil
}
func (o *ops) UpdateBackupStatus(_, _ string, _ string, _ int, url string, errMsg string) error {
	if url != "" {
		o.done <- url
	} else if errMsg != "" {
		o.done <- "error: " + errMsg
	}
	return nil
}

type rops struct {
	path   string
	closed bool
	done   chan error
}

func (r *rops) OpenVolumeDev(name string) (*os.File, string, error) {
	f, err := os.OpenFile(name, os.O_RDWR|os.O_CREATE, 0o600)
	return f, name, err
}
func (r *rops) CloseVolumeDev(f *os.File) error { r.closed = true; return f.Close() }
func (r *rops) UpdateRestoreStatus(_ string, _ int, err error) {
	if r.closed {
		r.done <- err
	}
}
func (r *rops) Stop()                      {}
func (r *rops) GetStopChan() chan struct{} { return make(chan struct{}) }

// ---- adapter process ----

type adapter struct {
	cmd    *exec.Cmd
	mu     sync.Mutex
	events []map[string]any
	stats  map[string]any
}

func startAdapter(t *testing.T) *adapter {
	t.Helper()
	a := &adapter{}
	cmd := exec.Command("bb", os.Getenv("PACK_SCRIPT"))
	cmd.Env = append(os.Environ(), "PACK_PORT=18080", "PACK_SIZE=8388608", "PACK_IDLE_MS=2000",
		"PACK_COMPACT_IDLE_MS=2000", "PACK_DEL_FLUSH_MS=500", "PACK_STATS_MS=200")
	out, _ := cmd.StdoutPipe()
	cmd.Stderr = os.Stderr
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	a.cmd = cmd
	ready := make(chan struct{})
	go func() {
		sc := bufio.NewScanner(out)
		sc.Buffer(make([]byte, 1<<20), 1<<20)
		once := sync.Once{}
		for sc.Scan() {
			line := sc.Text()
			fmt.Println("adapter:", line)
			if rest, ok := strings.CutPrefix(line, "PACK-EVENT "); ok {
				m := map[string]any{}
				_ = json.Unmarshal([]byte(rest), &m)
				a.mu.Lock()
				a.events = append(a.events, m)
				a.mu.Unlock()
				if m["ev"] == "ready" {
					once.Do(func() { close(ready) })
				}
			}
			if rest, ok := strings.CutPrefix(line, "PACK-STATS "); ok {
				m := map[string]any{}
				_ = json.Unmarshal([]byte(rest), &m)
				a.mu.Lock()
				a.stats = m
				a.mu.Unlock()
			}
		}
	}()
	select {
	case <-ready:
	case <-time.After(60 * time.Second):
		t.Fatal("adapter not ready")
	}
	return a
}

func (a *adapter) kill() { _ = syscall.Kill(-a.cmd.Process.Pid, syscall.SIGKILL); _ = a.cmd.Wait() }
func (a *adapter) event(ev string) map[string]any {
	a.mu.Lock()
	defer a.mu.Unlock()
	for i := len(a.events) - 1; i >= 0; i-- {
		if a.events[i]["ev"] == ev {
			return a.events[i]
		}
	}
	return nil
}
func (a *adapter) waitEvent(t *testing.T, ev string, d time.Duration) map[string]any {
	t.Helper()
	end := time.Now().Add(d)
	for time.Now().Before(end) {
		if e := a.event(ev); e != nil {
			return e
		}
		time.Sleep(100 * time.Millisecond)
	}
	t.Fatalf("no %s event", ev)
	return nil
}
func (a *adapter) stat(k string) float64 {
	a.mu.Lock()
	defer a.mu.Unlock()
	v, _ := a.stats[k].(float64)
	return v
}

// ---- helpers ----

func randBytes(n int) []byte { b := make([]byte, n); _, _ = rand.Read(b); return b }

func backup(t *testing.T, o *ops, snap string) (string, error) {
	t.Helper()
	cfg := &backupstore.DeltaBackupConfig{
		BackupName: "b-" + snap,
		Volume: &backupstore.Volume{Name: volName, Size: nBlocks * blockSize,
			CompressionMethod: "lz4", DataEngine: string(backupstore.DataEngineV1)},
		Snapshot:        &backupstore.Snapshot{Name: snap, CreatedTime: time.Now().UTC().Format(time.RFC3339)},
		DestURL:         destURL,
		DeltaOps:        o,
		ConcurrentLimit: 2,
		Parameters:      map[string]string{"backupBlockSize": fmt.Sprint(blockSize)},
	}
	if _, err := backupstore.CreateDeltaBlockBackup(cfg.BackupName, cfg); err != nil {
		return "", err
	}
	select {
	case r := <-o.done:
		if strings.HasPrefix(r, "error: ") {
			return "", fmt.Errorf("%s", r)
		}
		return r, nil
	case <-time.After(5 * time.Minute):
		return "", fmt.Errorf("backup timeout")
	}
}

func restoreAndCompare(t *testing.T, url string, want []byte, dir string) {
	t.Helper()
	f := filepath.Join(dir, fmt.Sprintf("restore-%d.img", time.Now().UnixNano()))
	r := &rops{done: make(chan error, 1)}
	if err := backupstore.RestoreDeltaBlockBackup(t.Context(), &backupstore.DeltaRestoreConfig{
		BackupURL: url, DeltaOps: r, Filename: f, ConcurrentLimit: 2}); err != nil {
		t.Fatalf("restore start: %v", err)
	}
	select {
	case err := <-r.done:
		if err != nil {
			t.Fatalf("restore: %v", err)
		}
	case <-time.After(5 * time.Minute):
		t.Fatal("restore timeout")
	}
	got, _ := os.ReadFile(f)
	if !bytes.Equal(got, want) {
		t.Fatalf("restore of %s differs (%d vs %d bytes)", url, len(got), len(want))
	}
	t.Logf("restore %s: identical (%d bytes)", url, len(got))
}

func newlyUploaded(t *testing.T, url string) int64 {
	t.Helper()
	info, err := backupstore.InspectBackup(url)
	if err != nil {
		t.Fatalf("inspect: %v", err)
	}
	return info.NewlyUploadedDataSize
}

// ---- the flow of spec §7.3, in miniature ----

func TestPackS3E2E(t *testing.T) {
	if os.Getenv("PACK_SCRIPT") == "" {
		t.Skip("run through run-e2e.sh")
	}
	dir := t.TempDir()
	o := &ops{snaps: map[string][]byte{}, done: make(chan string, 4)}
	g1 := randBytes(int(nBlocks * blockSize))
	o.snaps["s1"] = g1

	a := startAdapter(t)
	if b := a.event("boot"); b["packs"].(float64) != 0 {
		t.Fatalf("store not empty: %v", b)
	}

	// 1. interrupted full backup: kill the adapter after 16 of 24 blocks were read.
	var killOnce sync.Once
	o.onRead = func(n int) {
		if n == 16 {
			killOnce.Do(func() {
				// wait until some packs are durable, then kill
				for i := 0; i < 100 && a.stat("packs_uploaded") < 1; i++ {
					time.Sleep(100 * time.Millisecond)
				}
				t.Logf("killing adapter: packs_uploaded=%v", a.stat("packs_uploaded"))
				a.kill()
			})
		}
	}
	if _, err := backup(t, o, "s1"); err == nil {
		t.Fatal("interrupted backup unexpectedly succeeded")
	} else {
		t.Logf("interrupted backup failed as expected: %.120s", err)
	}
	o.onRead = nil

	a.kill()
	a = startAdapter(t)
	boot := a.event("boot")
	durable := int64(boot["block_bytes"].(float64))
	t.Logf("boot after kill: %v", boot)
	if durable <= 0 {
		t.Fatal("nothing durable before the kill: the test did not exercise resume")
	}

	// 2. resume: same data, new snapshot. Longhorn sends only what is not durable.
	// The in-progress cfg of the failed backup blocks GC; Longhorn removes it with the failed
	// backup. Here the failed backup's name is b-s1.
	o.snaps["s1b"] = g1
	u1, err := backup(t, o, "s1b")
	if err != nil {
		t.Fatalf("resume backup: %v", err)
	}
	n1 := newlyUploaded(t, u1)
	time.Sleep(6 * time.Second) // PACK-STATS is printed at most every 5 s
	live := int64(a.stat("live_block_bytes"))
	t.Logf("resume: newly=%d durable_before=%d live_after=%d", n1, durable, live)
	if n1 > live-durable+8*1024*1024 {
		t.Fatalf("not resumed: newly %d > live %d - durable %d + 1 pack", n1, live, durable)
	}
	if err := backupstore.DeleteDeltaBlockBackup(backupstore.EncodeBackupURL("b-s1", volName, destURL)); err != nil {
		t.Fatalf("delete failed backup: %v", err)
	}

	// 3. two incremental generations
	g2 := append([]byte{}, g1...)
	copy(g2[3*blockSize:], randBytes(int(4*blockSize)))
	o.snaps["s2"] = g2
	u2, err := backup(t, o, "s2")
	if err != nil {
		t.Fatalf("g2: %v", err)
	}
	g3 := append([]byte{}, g2...)
	copy(g3[10*blockSize:], randBytes(int(5*blockSize)))
	o.snaps["s3"] = g3
	u3, err := backup(t, o, "s3")
	if err != nil {
		t.Fatalf("g3: %v", err)
	}
	if n2 := newlyUploaded(t, u2); n2 > 5*blockSize {
		t.Fatalf("g2 not incremental: %d", n2)
	}

	// 4. full loss of the adapter's local state, then restore the newest generation.
	time.Sleep(3 * time.Second)
	before := a.stat("live_blocks")
	a.kill()
	a = startAdapter(t)
	if got := a.event("boot")["blocks"].(float64); got != before {
		t.Fatalf("rebuild mismatch: %v vs %v", got, before)
	}
	restoreAndCompare(t, u3, g3, dir)

	// 5. delete the oldest generation; GC deletes blocks; the adapter compacts.
	packsBefore := a.stat("packs")
	if err := backupstore.DeleteDeltaBlockBackup(u1); err != nil {
		t.Fatalf("delete g1: %v", err)
	}
	c := a.waitEvent(t, "compact", 60*time.Second)
	t.Logf("compaction: %v (packs before delete %v)", c, packsBefore)

	// 6. the remaining generations are intact, also after another restart.
	restoreAndCompare(t, u2, g2, dir)
	a.kill()
	a = startAdapter(t)
	restoreAndCompare(t, u3, g3, dir)

	// 7. a final cfg whose blocks are not durable is refused (commit gate, R1)
	// is covered by the unit tests; here: delete everything, the store becomes empty.
	if err := backupstore.DeleteBackupVolume(volName, destURL); err != nil {
		t.Fatalf("delete backup volume: %v", err)
	}
	time.Sleep(4 * time.Second)
	a.kill()
	a = startAdapter(t)
	b := a.event("boot")
	if b["packs"].(float64) != 0 || b["blocks"].(float64) != 0 || b["meta"].(float64) != 0 {
		t.Fatalf("store not empty after deleting the backup volume: %v", b)
	}
	a.kill()
}
