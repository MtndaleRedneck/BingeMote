using System.Security.AccessControl;

namespace BingeMoteHelper;

/// <summary>Pure, whole-descriptor comparison. Unreadable or non-exact descriptors
/// are foreign. Only the caller can decide whether a reservation is absent.</summary>
internal static class ReservationSddl
{
    internal enum Ownership { Ours, Legacy, Foreign }

    internal static Ownership Classify(string? sddl, string? sid)
    {
        if (string.IsNullOrWhiteSpace(sddl)) return Ownership.Foreign;
        string normalized;
        try
        {
            normalized = new RawSecurityDescriptor(sddl)
                .GetSddlForm(AccessControlSections.All);
        }
        catch { return Ownership.Foreign; }
        if (sid != null)
        {
            try
            {
                var ours = new RawSecurityDescriptor("D:(A;;GX;;;" + sid + ")")
                    .GetSddlForm(AccessControlSections.All);
                if (normalized == ours) return Ownership.Ours;
            }
            catch { }
        }
        try
        {
            var legacy = new RawSecurityDescriptor("D:(A;;GX;;;WD)")
                .GetSddlForm(AccessControlSections.All);
            if (normalized == legacy) return Ownership.Legacy;
        }
        catch { }
        return Ownership.Foreign;
    }
}
