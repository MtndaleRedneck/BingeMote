namespace BingeMoteHelper;

/// <summary>BingeMote's half of the split HelperWindow: only the lifecycle behavior that
/// genuinely differs from Zephyr's. Everything visual and shared lives in HelperWindow.cs,
/// which stays byte-identical between the two apps (namespace aside).</summary>
internal sealed partial class HelperWindow
{
    /// <summary>A vlcrc write that lost to a running VLC retries once VLC closes.</summary>
    partial void AfterConstructed()
    {
        var vlcrcRetry = new System.Windows.Forms.Timer { Interval = 15000 };
        vlcrcRetry.Tick += (_, _) => { try { VlcSetup.RetryPending(); } catch { } };
        vlcrcRetry.Start();
    }

    private partial string? CancelPairCodeCore()
    {
        string? name;
        // Same lock as /pair and expiry: a cancel landing between the pair handler's check and
        // its compare must never turn into an exception or a half-cleared state.
        lock (HttpServer.PairLock)
        {
            name = Program.PendingPhoneName;
            Program.PairCode = null;
            Program.PendingPhoneName = null;
        }
        return name;
    }

    // No rotation pending-state note in this app today: the note row stays hidden. Wire this to
    // VlcSetup.Pending only as a deliberate product decision.
    private partial bool VlcChangePending() => false;
    // Shipped BingeMote spacing after "Remove all phones..." (the pending note never shows here).
    private partial int PhonesTailGap() => 24;

    private partial void IssuePairCode(string pendingName, Program.PairedPhone? replaceFor)
    {
        lock (HttpServer.PairLock)
        {
            Program.PendingPhoneName = pendingName;
            Program.PairCode = Program.NewPairCode();
            Program.PairCodeIssuedUtc = DateTime.UtcNow;
            Program.PairFailures = 0;
        }
    }

    private partial bool AddPhoneRowExtras(Control row, Label name, Control remove, Program.PairedPhone ph, int rowWidth, Font removeFont, Color btnBg, Color text, Color muted, Color card)
    {
        // Shown while the entry cannot be used: the update's pairing reset knocked it out
        // (dead, can never connect) or it has not connected since this app started. The row
        // says WHY and offers the one-tap repair: a FRESH code for THIS entry. The re-pair
        // replaces the old entry only after the phone pairs with the new code, so the phone
        // keeps its slot, never twins.
        if (!ph.NeedsRepair && ph.LastSeenUtc != null) return false;
        var rePairW = FitWidth("Re-pair", removeFont, 72);
        var labelW = rowWidth - 14 - remove.Width - rePairW - 8 - 10 - 10;
        name.Top = 5;
        name.Height = name.PreferredHeight;
        name.Width = labelW;
        // A known reset says so; a phone that merely has not connected since this app started
        // gets the neutral wording - it may simply be off, and the row clears when it connects.
        var noteText = ph.NeedsRepair
            ? "The " + Branding.AppName + " update reset this pairing - tap Re-pair, then enter it in the app on this phone."
            : "Not connected yet - if it stays that way, tap Re-pair for a fresh code, then enter it in the app on this phone.";
        var note = new Label
        {
            Text = noteText,
            AutoEllipsis = true, AutoSize = false,
            Left = 14, Width = labelW,
            Top = row.Height - 20, Height = 16,
            Font = new Font("Segoe UI", 7.5f),
            ForeColor = muted, BackColor = card,
        };
        row.Controls.Add(note);
        var rePair = new ReadableButton
        {
            Text = "Re-pair", Width = rePairW, Height = 30,
            Left = remove.Left - rePairW - 8,
            Font = removeFont,
            BackColor = btnBg, ForeColor = text,
        };
        rePair.Click += (_, _) => StartRePair(ph);
        row.Controls.Add(rePair);
        remove.Top = (row.Height - remove.Height) / 2;
        return true;
    }

    private void RemovePhone(Program.PairedPhone ph)
    {
        if (!ConfirmDialog.Ask(this,
                "Remove " + ph.Name + "?",
                "Remove", detail: "It will no longer be able to control this PC.")) return;
        // Transactional: the removal is durable before it is reported; a failed save restores it.
        lock (Program.ConfigSaveLock)
        {
            lock (Program.PhonesLock) { Program.Phones.Remove(ph); }
            try { Program.SaveConfig(); }
            catch (Exception ex)
            {
                lock (Program.PhonesLock) { Program.Phones.Add(ph); }
                Program.Log("Phone removal could not be saved: " + ex.Message);
                NoteDialog.Show(this, "The change could not be saved on the PC. Try again in a moment.");
                return;
            }
        }
        Program.Log("Phone removed: " + ph.Name + " (" + Program.PhonesCount + " left).");
        RefreshPhones();
    }

    private void RemoveAllPhones()
    {
        if (Program.PhonesCount == 0) return;
        if (!ConfirmDialog.Ask(this,
                "Remove all phones?",
                "Remove all", detail: "They will no longer be able to control this PC.")) return;
        // Transactional: the removal is durable before it is reported; a failed save restores it.
        lock (Program.ConfigSaveLock)
        {
            Program.PairedPhone[] removed;
            lock (Program.PhonesLock) { removed = Program.Phones.ToArray(); Program.Phones.Clear(); }
            try { Program.SaveConfig(); }
            catch (Exception ex)
            {
                lock (Program.PhonesLock) { Program.Phones.AddRange(removed); }
                Program.Log("Phone removal could not be saved: " + ex.Message);
                NoteDialog.Show(this, "The change could not be saved on the PC. Try again in a moment.");
                return;
            }
        }
        Program.Log("All phones removed.");
        RefreshPhones();
    }

    private void StartRePair(Program.PairedPhone ph)
    {
        if (Program.StoreBroken)
        {
            NoteDialog.Show(this, "The saved pairing data on this PC " + Program.StoreBrokenReason + ", so BingeMote will not pair a phone until that is sorted out. Nothing was changed or deleted.");
            return;
        }
        IssuePairCode(ph.Name, ph);
        Program.Log("Fresh pairing code created to re-pair \"" + ph.Name + "\" (replaces its dead entry when the phone enters it).");
        TickStatus();
    }

    internal void ShowOffscreenAndCaptureWithName(string path, string name)
    {
        _nameBox.Text = name;
        ShowOffscreenAndCapture(path);
    }

    private partial Func<Task<string>> CreateDownload(string version, string exeUrl, string sha256, Action<string> setProgressText)
    {
        // Live numbers, never a bare percent: at a slow speed a percent creeps so slowly the
        // line looks frozen, while megabytes, speed and a time guess always move.
        var progress = new Progress<SelfUpdate.DownloadProgress>(dp =>
        {
            var gotMb = (dp.Got / 1048576.0).ToString("0.0");
            if (dp.Total > 0)
            {
                var totalMb = (dp.Total / 1048576.0).ToString("0.0");
                var left = dp.BytesPerSec > 0 ? TimeSpan.FromSeconds((dp.Total - dp.Got) / dp.BytesPerSec) : TimeSpan.Zero;
                var eta = dp.BytesPerSec > 0
                    ? (left.TotalMinutes >= 1.5 ? ", about " + (int)Math.Ceiling(left.TotalMinutes) + " min left" : ", about " + Math.Max((int)Math.Ceiling(left.TotalSeconds), 1) + " s left")
                    : "";
                var pct = (int)Math.Min(100, dp.Got * 100 / dp.Total);
                setProgressText("Downloading update: " + pct + "% (" + gotMb + " of " + totalMb + " MB) - " + SelfUpdate.FormatSpeed(dp.BytesPerSec) + eta);
            }
            else
            {
                setProgressText("Downloading update: " + gotMb + " MB - " + SelfUpdate.FormatSpeed(dp.BytesPerSec));
            }
        });
        return () => SelfUpdate.Download(version, exeUrl, sha256, progress);
    }
}
