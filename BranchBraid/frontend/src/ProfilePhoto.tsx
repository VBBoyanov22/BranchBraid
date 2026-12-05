import { useRef, useState, type ChangeEvent } from "react";
import { postWithCsrf } from "./auth-request";
import { AccountAvatar, type WorkspaceAccount } from "./WorkspacePage";

const supportedTypes = ["image/jpeg", "image/png", "image/webp"];
const maxFileSize = 10 * 1024 * 1024;

async function resizePhoto(file: File) {
  const bitmap = await createImageBitmap(file, { imageOrientation: "from-image" });
  try {
    const cropSize = Math.min(bitmap.width, bitmap.height);
    const size = Math.min(256, cropSize);
    const canvas = document.createElement("canvas");
    canvas.width = size;
    canvas.height = size;
    const context = canvas.getContext("2d");
    if (!context || size === 0) throw new Error("Image could not be resized");
    context.imageSmoothingQuality = "high";
    context.drawImage(bitmap, (bitmap.width - cropSize) / 2, (bitmap.height - cropSize) / 2, cropSize, cropSize,
      0, 0, size, size);
    return await new Promise<Blob>((resolve, reject) => {
      canvas.toBlob((blob) => blob ? resolve(blob) : reject(new Error("Image could not be resized")), "image/png");
    });
  } finally {
    bitmap.close();
  }
}

export function ProfilePhoto({ account, onChange }: { account: WorkspaceAccount; onChange: (version: string | null) => void }) {
  const picker = useRef<HTMLInputElement>(null);
  const [working, setWorking] = useState(false);
  const [status, setStatus] = useState("");
  const [error, setError] = useState("");

  async function save(photo: Blob | null) {
    const endpoint = "/v1/auth/account/avatar";
    const form = photo ? new FormData() : undefined;
    if (photo) form?.set("photo", photo, "avatar.png");
    const response = await postWithCsrf(photo ? endpoint : endpoint + "/remove", form);
    if (response.status === 401) {
      window.location.replace("/login");
      return;
    }
    if (!response.ok) throw new Error("Avatar could not be saved");
    const version = photo ? (await response.json()).avatarVersion : null;
    onChange(version);
    setStatus(photo ? "Profile photo updated." : "Profile photo removed.");
  }

  async function selectPhoto(event: ChangeEvent<HTMLInputElement>) {
    const file = event.currentTarget.files?.[0];
    event.currentTarget.value = "";
    if (!file) return;
    setStatus("");
    setError("");
    if (!supportedTypes.includes(file.type) || file.size > maxFileSize) {
      setError("Choose a JPEG, PNG, or WebP image up to 10 MB.");
      return;
    }

    setWorking(true);
    try {
      let photo: Blob;
      try {
        photo = await resizePhoto(file);
      } catch {
        setError("Could not read this photo. Try a different image.");
        return;
      }
      await save(photo);
    } catch {
      setError("Could not upload your photo. Try again.");
    } finally {
      setWorking(false);
    }
  }

  async function remove() {
    setStatus("");
    setError("");
    setWorking(true);
    try {
      await save(null);
    } catch {
      setError("Could not remove your photo. Try again.");
    } finally {
      setWorking(false);
    }
  }

  return (
    <div className="account-identity">
      <AccountAvatar account={account} className="account-profile-avatar" />
      <div className="account-photo-info">
        <strong>{account.displayName || account.email}</strong>
        <p>Workspace member</p>
        <p className="account-photo-hint" id="account-photo-hint">JPEG, PNG, or WebP up to 10 MB. Photos are cropped to a square.</p>
        {status && <p className="account-feedback" role="status">{status}</p>}
        {error && <p className="account-feedback" role="alert">{error}</p>}
      </div>
      <div className="account-photo-actions">
        <input ref={picker} type="file" accept={supportedTypes.join(",")} onChange={selectPhoto} hidden />
        <button type="button" className="button account-secondary" aria-describedby="account-photo-hint"
          disabled={working} aria-busy={working} onClick={() => picker.current?.click()}>
          {working ? "Working…" : account.avatarVersion ? "Change photo" : "Upload photo"}
        </button>
        {account.avatarVersion && <button type="button" className="account-remove-photo" disabled={working} onClick={remove}>Remove photo</button>}
      </div>
    </div>
  );
}
