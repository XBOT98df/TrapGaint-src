import React, { useEffect, useMemo, useState } from 'react';
import { invoke, convertFileSrc } from "@tauri-apps/api/core";
import { Minus, Plus } from "lucide-react";
import { SkinViewer } from "@/components/SkinViewer";

export interface SpiralGalleryProps {
  images?: string[];
}

interface PartnershipCard {
  id: string;
  tier: string;
  title: string;
  description: string;
  image?: string;
  images?: string[];
  youtubeLink?: string;
}

/** What the backend stores for an uploaded glyph. Field names are the Rust ones. */
interface CustomNametag {
  /** Selection id for this upload, `custom-<n>`. Also its card id. */
  id: string;
  name: string;
  source_path: string;
  icon_path: string;
  icon_width: number;
  icon_height: number;
  updated_at: number;
}

/** An upload after the backend has had a go at cutting its backdrop out. */
interface PreparedUpload {
  image_data: string;
  width: number;
  height: number;
  removed_background: boolean;
}

/** Ten petals, as the Uiverse spinner expects. The petals fan roughly 27px out
 *  from the 9px container, so a 2x scale needs a ~128px box to sit in without
 *  reaching over the caption underneath it. */
const UploadSpinner: React.FC = () => (
  <div className="relative h-32 w-32 flex items-center justify-center">
    <div className="spinner scale-[2]">
      {Array.from({ length: 10 }).map((_, index) => (
        <div key={index} />
      ))}
    </div>
  </div>
);

const PARTNERSHIPS_DATA: PartnershipCard[] = [
  {
    id: "nametag-dragon",
    tier: "NAMETAG",
    title: "Dragon Nametag",
    description: "Exclusive Dragon nametag design.",
    image: "/nametag/dragon.png"
  },
  {
    id: "nametag-apple",
    tier: "NAMETAG",
    title: "Apple Nametag",
    description: "Fresh Apple nametag design.",
    image: "/nametag/apple.png"
  },
  {
    id: "nametag-bannana",
    tier: "NAMETAG",
    title: "Banana Nametag",
    description: "Vibrant Banana nametag design.",
    image: "/nametag/bannana.png"
  },
  {
    id: "nametag-lime",
    tier: "NAMETAG",
    title: "Lime Nametag",
    description: "Zesty Lime nametag design.",
    image: "/nametag/lime.png"
  },
  {
    id: "nametag-watermellon",
    tier: "NAMETAG",
    title: "Watermelon Nametag",
    description: "Juicy Watermelon nametag design.",
    image: "/nametag/watermellon.png"
  },
  {
    id: "nametag-carrot",
    tier: "NAMETAG",
    title: "Carrot Nametag",
    description: "Crunchy Carrot nametag design.",
    image: "/nametag/carrot.png"
  },
  {
    id: "nametag-lotus",
    tier: "NAMETAG",
    title: "Lotus Nametag",
    description: "Elegant Lotus nametag design.",
    image: "/nametag/lotus.png"
  },
  {
    id: "nametag-cactus",
    tier: "NAMETAG",
    title: "Cactus Nametag",
    description: "Prickly Cactus nametag design.",
    image: "/nametag/cactus.png"
  },
  {
    id: "nametag-claude",
    tier: "NAMETAG",
    title: "Claude Nametag",
    description: "Claude nametag design.",
    image: "/nametag/claude.png"
  },
  {
    id: "nametag-unkown",
    tier: "NAMETAG",
    title: "Enigma Nametag",
    description: "Shrouded in mystery, reveal your true aura.",
    image: "/nametag/unkown.png"
  }
];

const ITEMS_PER_PAGE = 4;

/** Card id an earlier launcher used when there could only be one upload. A
 *  selection saved then still names it, so it is resolved to the first upload
 *  rather than left pointing at a card that no longer exists. */
const LEGACY_CUSTOM_CARD_ID = "nametag-custom";
/** Prefix of the per-upload ids the backend hands out: `custom-1`, and so on. */
const CUSTOM_ID_PREFIX = "custom-";
/** Matches MAX_CUSTOM_NAMETAGS in the backend. */
const MAX_CUSTOM_NAMETAGS = 24;
/** Matches MAX_UPLOAD_BYTES in the backend, so the message comes from here. */
const MAX_UPLOAD_BYTES = 8 * 1024 * 1024;
const DEFAULT_CARD_ID = PARTNERSHIPS_DATA[0].id;
const NAMETAG_SCALES_STORAGE_KEY = 'trapgaint_nametag_scales';
const DEFAULT_NAMETAG_SCALE = 100;
const NAMETAG_SCALE_STEP = 20;
const MIN_NAMETAG_SCALE = 20;
// The launcher preview can be enlarged further for easier inspection. The
// in-game agent maps the upper range into the nametag strip's safe line box.
const MAX_NAMETAG_SCALE = 150;

const clampNametagScale = (value: number): number =>
  Math.min(MAX_NAMETAG_SCALE, Math.max(MIN_NAMETAG_SCALE, Math.round(value / NAMETAG_SCALE_STEP) * NAMETAG_SCALE_STEP));

const readNametagScales = (): Record<string, number> => {
  try {
    const parsed = JSON.parse(localStorage.getItem(NAMETAG_SCALES_STORAGE_KEY) || '{}');
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {};

    return Object.fromEntries(
      Object.entries(parsed)
        .filter(([, value]) => typeof value === 'number' && Number.isFinite(value))
        .map(([id, value]) => [id, clampNametagScale(value as number)])
    );
  } catch {
    return {};
  }
};

function getCardGlow(id: string) {
  // Use orange for all TrapGaint nametags
  return { c1: '#9a3412', c2: '#ea580c', c3: '#fb923c', c4: '#fff7ed' };
}

/** Whether a card is one of the uploads rather than a shipped design. */
const isCustomCardId = (id: string): boolean =>
  id === LEGACY_CUSTOM_CARD_ID || id.startsWith(CUSTOM_ID_PREFIX);

/** Persisted selection, falling back to the first design. */
const readSelectedId = (): string => {
  try {
    return localStorage.getItem('trapgaint_nametag_id') || DEFAULT_CARD_ID;
  } catch {
    return DEFAULT_CARD_ID;
  }
};

/** The signed-in name, so the preview reads the way the game will. */
const readPlayerName = (): string => {
  try {
    const account = JSON.parse(localStorage.getItem('dragon_current_account') || 'null');
    const name = account?.username;
    return typeof name === 'string' && name.trim() ? name.trim() : 'Player';
  } catch {
    return 'Player';
  }
};

const readFileAsDataUrl = (file: File): Promise<string> =>
  new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => {
      const result = reader.result;
      if (typeof result === 'string') resolve(result);
      else reject(new Error('Could not read that file.'));
    };
    reader.onerror = () => reject(reader.error || new Error('Could not read that file.'));
    reader.readAsDataURL(file);
  });

/** Asset URL for a stored file, busted by the save timestamp so a replaced
 *  upload does not keep showing the previous image from cache. */
const storedImageUrl = (path: string, version: number): string => {
  try {
    return `${convertFileSrc(path)}?v=${version}`;
  } catch {
    return '';
  }
};

/** Every stored upload, or none outside the desktop shell where there is no
 *  backend to ask. */
const loadCustomNametags = async (): Promise<CustomNametag[]> => {
  try {
    return (await invoke<CustomNametag[]>('get_custom_nametags')) ?? [];
  } catch (error) {
    console.warn('[Nametag] Could not read the stored custom nametags:', error);
    return [];
  }
};

export const SpiralGallery: React.FC<SpiralGalleryProps> = () => {
  const [selectedPartnerId, setSelectedPartnerId] = useState<string | null>(readSelectedId);
  // Designs added after the first four live on a later page, so open on the page
  // that holds the current selection instead of always starting at page one.
  const [currentPage, setCurrentPage] = useState(() => {
    const index = PARTNERSHIPS_DATA.findIndex(partner => partner.id === readSelectedId());
    return index < 0 ? 0 : Math.floor(index / ITEMS_PER_PAGE);
  });
  const [isCustomPageOpen, setIsCustomPageOpen] = useState(false);
  const [customNametags, setCustomNametags] = useState<CustomNametag[]>([]);
  /** The upload the editor is working on, or null when it is adding a new one. */
  const [editingId, setEditingId] = useState<string | null>(null);
  const [customName, setCustomName] = useState('');
  const [pendingUpload, setPendingUpload] = useState<{ dataUrl: string; fileName: string } | null>(null);
  const [isPreparing, setIsPreparing] = useState(false);
  const [status, setStatus] = useState<{ tone: 'error' | 'info'; text: string } | null>(null);
  const [isSaving, setIsSaving] = useState(false);
  const [nametagScales, setNametagScales] = useState<Record<string, number>>(readNametagScales);
  /** Read once: the account cannot change while this screen is open. */
  const [playerName] = useState(readPlayerName);

  // The uploads have to be fetched before their cards can exist, so a selection
  // survives a launcher restart rather than pointing at nothing.
  useEffect(() => {
    let cancelled = false;
    (async () => {
      const stored = await loadCustomNametags();
      if (cancelled || stored.length === 0) return;
      setCustomNametags(stored);

      // A selection saved when there could only be one upload names a card id
      // that no longer exists; it meant the first upload, so say so.
      const selected = readSelectedId();
      const resolved = selected === LEGACY_CUSTOM_CARD_ID ? stored[0].id : selected;
      if (resolved !== selected) persistSelection(resolved);
      // Uploads are appended after the shipped designs, so a selected upload can
      // be on a page the gallery would not otherwise open on.
      const order = [...PARTNERSHIPS_DATA.map(card => card.id), ...stored.map(entry => entry.id)];
      const index = order.indexOf(resolved);
      if (index >= 0) setCurrentPage(Math.floor(index / ITEMS_PER_PAGE));
    })();
    return () => { cancelled = true; };
  }, []);

  const cards = useMemo<PartnershipCard[]>(
    () => [
      ...PARTNERSHIPS_DATA,
      ...customNametags.map(entry => ({
        id: entry.id,
        tier: "NAMETAG",
        // The backend gives every upload a name no other upload has, so this is
        // only a guard against a record from some future version.
        title: entry.name || entry.id,
        description: "Your own uploaded nametag design.",
        image: storedImageUrl(entry.source_path, entry.updated_at),
      })),
    ],
    [customNametags]
  );

  const totalPages = Math.max(1, Math.ceil(cards.length / ITEMS_PER_PAGE));
  // Removing the upload can drop the last page out from under the viewer.
  useEffect(() => {
    setCurrentPage(page => Math.min(page, totalPages - 1));
  }, [totalPages]);

  const pageItems = cards.slice(currentPage * ITEMS_PER_PAGE, (currentPage + 1) * ITEMS_PER_PAGE);

  const persistSelection = (id: string) => {
    setSelectedPartnerId(id);
    try { localStorage.setItem('trapgaint_nametag_id', id); } catch (e) {}
  };

  const selectCard = (id: string) => {
    persistSelection(id);
    try { new Audio('/select.mp3').play(); } catch (e) {}
  };

  const adjustNametagScale = (id: string, direction: -1 | 1) => {
    persistSelection(id);
    setNametagScales(current => {
      const currentScale = current[id] ?? DEFAULT_NAMETAG_SCALE;
      const nextScale = clampNametagScale(currentScale + direction * NAMETAG_SCALE_STEP);
      const next = { ...current, [id]: nextScale };
      try { localStorage.setItem(NAMETAG_SCALES_STORAGE_KEY, JSON.stringify(next)); } catch (e) {}
      return next;
    });
  };

  /** The stored upload being edited, or null while adding a new one. */
  const editingEntry = editingId
    ? customNametags.find(entry => entry.id === editingId) ?? null
    : null;

  const previewUrl = pendingUpload
    ? pendingUpload.dataUrl
    : editingEntry
      ? storedImageUrl(editingEntry.source_path, editingEntry.updated_at)
      : '';

  /** Open the editor on a blank slate. Without clearing the editing target the
   *  button could only ever reopen the previous upload. */
  const beginAddCustom = () => {
    setEditingId(null);
    setCustomName('');
    setPendingUpload(null);
    setStatus(
      customNametags.length >= MAX_CUSTOM_NAMETAGS
        ? { tone: 'error', text: `You already have ${MAX_CUSTOM_NAMETAGS} nametags; remove one to add another.` }
        : null
    );
    setIsCustomPageOpen(true);
  };

  /** Open the editor on an upload that already exists. */
  const beginEditCustom = (entry: CustomNametag) => {
    setEditingId(entry.id);
    setCustomName(entry.name);
    setPendingUpload(null);
    setStatus(null);
    setIsCustomPageOpen(true);
  };

  const handleFilePick = async (event: React.ChangeEvent<HTMLInputElement>) => {
    const file = event.target.files?.[0];
    // Clearing the input lets the same file be picked again after a failure.
    event.target.value = '';
    if (!file || isPreparing) return;

    if (!(file.type === 'image/png' || file.name.toLowerCase().endsWith('.png'))) {
      setStatus({ tone: 'error', text: 'Nametag glyphs have to be PNG images.' });
      return;
    }
    if (file.size > MAX_UPLOAD_BYTES) {
      setStatus({
        tone: 'error',
        text: `That PNG is ${(file.size / (1024 * 1024)).toFixed(1)} MB; the limit is ${MAX_UPLOAD_BYTES / (1024 * 1024)} MB.`,
      });
      return;
    }

    let dataUrl: string;
    try {
      dataUrl = await readFileAsDataUrl(file);
    } catch (error) {
      setStatus({ tone: 'error', text: String(error) });
      return;
    }

    // Cutting the backdrop out takes a moment on a large image, and the preview
    // should show the finished cut-out rather than flashing the raw upload first.
    setPendingUpload(null);
    setIsPreparing(true);
    setStatus(null);
    try {
      const prepared = await invoke<PreparedUpload>('prepare_custom_nametag', {
        imageData: dataUrl,
      });
      setPendingUpload({
        dataUrl: `data:image/png;base64,${prepared.image_data}`,
        fileName: file.name,
      });
      setStatus({
        tone: 'info',
        // The file name is already under the preview, so it is not repeated here.
        text: prepared.removed_background
          ? 'Background removed.'
          : 'No flat background to remove; using it as it is.',
      });
    } catch (error) {
      // A failed cut-out is no reason to block the upload: the glyph still works,
      // it just keeps whatever it was drawn on.
      console.warn('[Nametag] Could not remove the background:', error);
      setPendingUpload({ dataUrl, fileName: file.name });
      setStatus({ tone: 'info', text: 'Kept the image as uploaded; its background could not be removed.' });
    } finally {
      setIsPreparing(false);
    }
  };

  const handleSave = async () => {
    if (isSaving || isPreparing) return;
    if (!pendingUpload && !editingEntry) {
      setStatus({ tone: 'error', text: 'Choose a PNG first.' });
      return;
    }
    if (!editingEntry && customNametags.length >= MAX_CUSTOM_NAMETAGS) {
      setStatus({ tone: 'error', text: `You already have ${MAX_CUSTOM_NAMETAGS} nametags; remove one to add another.` });
      return;
    }

    setIsSaving(true);
    try {
      // A null id adds a nametag; an empty image tells the backend to keep the
      // stored glyph of the one being edited and only take the new name.
      const saved = await invoke<CustomNametag>('save_custom_nametag', {
        id: editingId,
        name: customName,
        imageData: pendingUpload?.dataUrl ?? '',
      });
      setCustomNametags(await loadCustomNametags());
      setPendingUpload(null);
      setEditingId(null);
      selectCard(saved.id);
      setStatus(null);
      setIsCustomPageOpen(false);
    } catch (error) {
      setStatus({ tone: 'error', text: String(error) });
    } finally {
      setIsSaving(false);
    }
  };

  const handleRemove = async () => {
    if (isSaving || !editingEntry) return;
    const removedId = editingEntry.id;
    setIsSaving(true);
    try {
      await invoke('delete_custom_nametag', { id: removedId });
      const remaining = await loadCustomNametags();
      setCustomNametags(remaining);
      setPendingUpload(null);
      setCustomName('');
      setEditingId(null);
      setStatus(null);
      setIsCustomPageOpen(false);
      // A selection with no card behind it would launch without any glyph.
      if (readSelectedId() === removedId) persistSelection(remaining[0]?.id ?? DEFAULT_CARD_ID);
    } catch (error) {
      setStatus({ tone: 'error', text: String(error) });
    } finally {
      setIsSaving(false);
    }
  };

  const customPageOverlay = isCustomPageOpen && (
      <div className="absolute inset-0 z-[200] bg-black/70 backdrop-blur-sm flex items-end justify-center">
        <style>{`
          @keyframes apple-slide-up-nametag {
            from { opacity: 0; transform: translateY(100%); }
            to { opacity: 1; transform: translateY(0); }
          }
        `}</style>
        {/* The Dialog Box */}
        <div 
          className="w-full max-w-[800px] bg-black border border-white/10 border-b-0 shadow-2xl flex flex-col overflow-hidden rounded-t-[24px] rounded-b-none"
          style={{ 
            fontFamily: "'ClashDisplay', sans-serif",
            animation: "apple-slide-up-nametag 0.8s cubic-bezier(0.2, 0.8, 0.2, 1) forwards"
          }}
        >
          {/* Input Cell */}
          <div className="relative border-b border-white/10 flex bg-transparent">
            <input
              id="custom-nametag-name"
              type="text"
              placeholder="Nametag Name"
              value={customName}
              onChange={(event) => setCustomName(event.target.value.slice(0, 32))}
              maxLength={32}
              autoComplete="off"
              spellCheck={false}
              className="w-full px-6 py-6 bg-transparent text-center text-white placeholder-white/40 focus:outline-none focus:bg-white/5 transition-all text-sm font-light tracking-wide hover:bg-white/5"
            />
            <span className="absolute right-6 top-1/2 -translate-y-1/2 text-[10px] text-white/30 tracking-widest pointer-events-none">
              {customName.trim().length}/32
            </span>
          </div>

          {/* Upload Cell */}
          <div className="relative border-b border-white/10 bg-transparent flex flex-col">
            <label
              className={`w-full h-64 bg-transparent text-white transition-all duration-300 font-light tracking-wide text-sm flex flex-col items-center justify-center text-center overflow-hidden p-6 ${
                isPreparing
                  ? 'cursor-wait'
                  : 'hover:bg-white/5 cursor-pointer'
              }`}
            >
              {isPreparing ? (
                <>
                  <UploadSpinner />
                  <span className="mt-3 text-xs text-white/50">Removing background…</span>
                </>
              ) : previewUrl ? (
                <>
                  <div className="flex-1 min-h-0 w-full flex items-center justify-center">
                    <img
                      src={previewUrl}
                      alt="Nametag preview"
                      className="max-h-full max-w-full object-contain drop-shadow-[0_10px_20px_rgba(0,0,0,0.5)]"
                    />
                  </div>
                  <span className="mt-3 text-[10px] text-white/40">
                    {pendingUpload ? pendingUpload.fileName : editingEntry ? `Saved ${editingEntry.icon_width}x${editingEntry.icon_height}` : ''}
                  </span>
                </>
              ) : (
                <>
                  <svg className="w-8 h-8 mb-3 opacity-50" fill="none" stroke="currentColor" viewBox="0 0 24 24"><path strokeLinecap="round" strokeLinejoin="round" strokeWidth={1.5} d="M4 16v1a3 3 0 003 3h10a3 3 0 003-3v-1m-4-8l-4-4m0 0L8 8m4-4v12" /></svg>
                  <span className="text-white/80 text-sm">Upload PNG</span>
                  <span className="mt-1 text-[10px] text-white/40">up to {MAX_UPLOAD_BYTES / (1024 * 1024)} MB</span>
                </>
              )}
              <input type="file" className="hidden" accept=".png,image/png" disabled={isPreparing} onChange={handleFilePick} />
            </label>

          </div>

          {/* Action Buttons Cell */}
          <div className="grid grid-cols-2 bg-transparent">
            <button 
              onClick={() => setIsCustomPageOpen(false)}
              className="py-5 border-r border-white/10 bg-transparent text-white hover:bg-white/10 transition-colors text-sm font-medium tracking-wide"
            >
              Cancel
            </button>
            <button
              onClick={handleSave}
              disabled={
                isSaving || isPreparing || (!pendingUpload && !editingEntry) || (!editingEntry && customNametags.length >= MAX_CUSTOM_NAMETAGS)
              }
              className="py-5 bg-transparent text-white hover:bg-white/10 transition-colors text-sm font-medium tracking-wide disabled:opacity-50 disabled:cursor-not-allowed"
            >
              {isSaving ? 'Saving…' : editingEntry ? 'Save' : 'Add'}
            </button>
          </div>
        </div>
      </div>
  );

  return (
    <div className="absolute inset-0 flex items-center justify-center p-8 overflow-hidden z-10 bg-black">
      {/* Background image made bigger matching instruction */}
      <div 
        className="absolute inset-0 z-0 pointer-events-none opacity-[0.85]" 
        style={{
          backgroundImage: 'url(/daily.png)',
          backgroundSize: 'cover',
          backgroundPosition: 'center',
          backgroundRepeat: 'no-repeat',
          transform: 'scale(1.28)'
        }} 
      />

      {/* Upper Header Fade exactly matching other screens */}
      <div 
        className="absolute top-0 left-0 right-0 h-64 pointer-events-none z-10"
        style={{
          background: 'linear-gradient(to bottom, rgba(0,0,0,1) 0%, rgba(0,0,0,0.95) 10%, rgba(0,0,0,0.9) 20%, rgba(0,0,0,0.8) 30%, rgba(0,0,0,0.7) 40%, rgba(0,0,0,0.5) 50%, rgba(0,0,0,0.3) 60%, rgba(0,0,0,0.15) 70%, rgba(0,0,0,0.05) 80%, transparent 100%)',
        }}
      />

      {/* W (Backward/Left) Button exactly as in CHOOSE YOUR SKIN */}
      <button 
        onClick={() => {
          setCurrentPage(prev => Math.max(0, prev - 1));
          try { new Audio('/select.mp3').play(); } catch (e) {}
        }}
        className="absolute left-8 top-[58%] -translate-y-1/2 z-[100] p-4 transition-all duration-150 shrink-0 hover:scale-110 active:scale-95"
      >
        <img src="/Wkeu.png" alt="W Key Backward" className="w-48 h-48 drop-shadow-2xl object-contain" />
      </button>

      {/* S (Forward/Right) Button exactly as in CHOOSE YOUR SKIN */}
      <button 
        onClick={() => {
          setCurrentPage(prev => Math.min(totalPages - 1, prev + 1));
          try { new Audio('/select.mp3').play(); } catch (e) {}
        }}
        className="absolute right-8 top-[58%] -translate-y-1/2 z-[100] p-4 transition-all duration-150 shrink-0 hover:scale-110 active:scale-95"
      >
        <img src="/Skeu.png" alt="S Key Forward" className="w-48 h-48 drop-shadow-2xl object-contain" />
      </button>

      {/* Centered Container matching CHOOSE YOUR SKIN */}
      <div className="max-w-6xl w-full relative z-20">
        <div className="text-center mb-10">
          <h2
            className="text-5xl md:text-6xl font-extralight text-white tracking-wider leading-none mb-3"
            style={{
              fontFamily: "'ClashDisplay', sans-serif",
              textShadow:
                '0 0 40px rgba(255,255,255,0.12), 0 2px 24px rgba(0,0,0,0.55)',
              letterSpacing: '0.08em',
              fontWeight: 200,
            }}
          >
            Nametags
            <span className="block md:inline md:ml-3 bg-gradient-to-r from-white via-amber-100 to-white/70 bg-clip-text text-transparent font-extralight">
              only
            </span>
          </h2>
        </div>

        {/* Custom Pill Button on Right Corner */}
        <div className="flex justify-end items-center gap-3 mb-4 pr-2">
          {customNametags.length > 0 && (
            <span
              className="text-[11px] text-zinc-500 tracking-widest"
              style={{ fontFamily: "'ClashDisplay', sans-serif" }}
            >
              {customNametags.length}/{MAX_CUSTOM_NAMETAGS} uploaded
            </span>
          )}
          <button
            onClick={beginAddCustom}
            aria-label="Add custom nametag"
            className="p-2 rounded-full border-[0.5px] border-white/40 bg-transparent text-white hover:bg-white/10 transition-all duration-300 flex items-center justify-center hover:scale-105 active:scale-95"
          >
            <Plus className="w-5 h-5" strokeWidth={1.5} />
          </button>
        </div>

        {/* Wireframe Grid Container (logo-cloud-2 inspired) */}
        <div className="relative grid grid-cols-2 border-x border-white/10 md:grid-cols-4 max-w-6xl mx-auto w-full">
          <div className="-translate-x-1/2 -top-px pointer-events-none absolute left-1/2 w-screen border-t border-white/10" />

          {pageItems.map((partner, index) => {
            const isSelected = selectedPartnerId === partner.id;
            const nametagScale = nametagScales[partner.id] ?? DEFAULT_NAMETAG_SCALE;
            // Mobile: 2 cols, 2 rows (if 4 items). Desktop: 4 cols, 1 row.
            const borderClasses = `
              ${index % 2 === 0 ? 'border-r' : ''} 
              ${index < 2 ? 'border-b md:border-b-0' : ''} 
              ${index < 3 ? 'md:border-r' : ''} 
              border-white/10
            `;

            return (
              <div
                key={partner.id}
                onClick={() => selectCard(partner.id)}
                className={`relative flex flex-col justify-between min-h-[380px] cursor-pointer transition-colors duration-200 p-6 group overflow-hidden ${borderClasses} ${
                  isSelected 
                    ? 'bg-transparent text-white' 
                    : 'bg-transparent text-zinc-300 hover:bg-white/5'
                }`}
              >
                {/* Plus icons for grid intersections */}
                {index === 0 && (
                  <Plus className="-right-[12.5px] -bottom-[12.5px] absolute z-10 size-6 text-white/20 md:hidden" strokeWidth={1} />
                )}
                {index !== 3 && (
                  <Plus className="-right-[12.5px] -top-[12.5px] absolute z-10 size-6 text-white/20 hidden md:block" strokeWidth={1} />
                )}
                {index !== 3 && (
                  <Plus className="-right-[12.5px] -bottom-[12.5px] absolute z-10 size-6 text-white/20 hidden md:block" strokeWidth={1} />
                )}

                {/* Top Header inside Column */}
                <div className="relative z-10 flex flex-col items-center justify-center text-sm font-light tracking-wider space-y-1">
                  <div 
                    className={`text-base font-light tracking-wide ${isSelected ? 'text-white' : 'text-zinc-300'}`}
                    style={{ fontFamily: "'ClashDisplay', sans-serif", fontWeight: 300 }}
                  >
                    <span>{partner.title}</span>
                  </div>
                  <div
                    className="text-[11px] font-extralight tracking-widest text-center text-white"
                    style={{ fontFamily: "'ClashDisplay', sans-serif", fontWeight: 200 }}
                  >
                    {isCustomCardId(partner.id) ? 'Your upload' : 'By TrapGaint Studio'}
                  </div>
                </div>

                {/* Center Showcase Area */}
                <div className="relative z-10 flex-1 flex items-center justify-center py-10 my-4">
                  {partner.images ? (
                    <div className="flex items-center justify-center gap-3">
                      {partner.images.map((img, idx) => (
                        <React.Fragment key={idx}>
                          <img 
                            src={img} 
                            alt={partner.title} 
                            className={`object-contain transition-transform duration-500 hover:scale-110 ${
                              img.includes('edz.png') ? 'w-24 h-24 rounded-full border border-white/20 object-cover' : 'w-24 h-auto'
                            }`} 
                          />
                          {idx === 0 && <span className="text-white/40 text-xl font-light">X</span>}
                        </React.Fragment>
                      ))}
                    </div>
                  ) : (
                    <div
                      className="flex items-center justify-center transition-transform duration-300"
                      style={{ transform: `scale(${nametagScale / 100})` }}
                    >
                      <img
                        src={partner.image}
                        alt={partner.title}
                        className="max-w-[200px] max-h-[180px] w-auto h-auto object-contain transition-transform duration-500 hover:scale-110"
                      />
                    </div>
                  )}
                </div>


                {!isCustomCardId(partner.id) && (
                  <div
                    className="absolute bottom-0 left-0 right-0 h-[20%] grid grid-cols-2 bg-black/85 backdrop-blur-sm opacity-0 group-hover:opacity-100 transition-opacity duration-300 z-20"
                    style={{ fontFamily: "'ClashDisplay', sans-serif" }}
                  >
                    <button
                      type="button"
                      onClick={(event) => {
                        event.stopPropagation();
                        adjustNametagScale(partner.id, -1);
                      }}
                      disabled={nametagScale <= MIN_NAMETAG_SCALE}
                      aria-label={`Decrease ${partner.title} size by ${NAMETAG_SCALE_STEP} percent`}
                      className="flex items-center justify-center gap-2 border-r border-white/15 text-white hover:bg-white/10 disabled:opacity-30 disabled:cursor-not-allowed transition-colors"
                    >
                      <Minus className="h-5 w-5" strokeWidth={1.5} />
                      <span className="text-[10px] font-light tracking-[0.14em]">{NAMETAG_SCALE_STEP}%</span>
                    </button>
                    <button
                      type="button"
                      onClick={(event) => {
                        event.stopPropagation();
                        adjustNametagScale(partner.id, 1);
                      }}
                      disabled={nametagScale >= MAX_NAMETAG_SCALE}
                      aria-label={`Increase ${partner.title} size by ${NAMETAG_SCALE_STEP} percent`}
                      className="flex items-center justify-center gap-2 text-white hover:bg-white/10 disabled:opacity-30 disabled:cursor-not-allowed transition-colors"
                    >
                      <span className="text-[10px] font-light tracking-[0.14em]">{NAMETAG_SCALE_STEP}%</span>
                      <Plus className="h-5 w-5" strokeWidth={1.5} />
                    </button>
                  </div>
                )}

                {isCustomCardId(partner.id) && (
                  <button
                    onClick={async (event) => {
                      event.stopPropagation();
                      try {
                        await invoke('delete_custom_nametag', { id: partner.id });
                        const remaining = await loadCustomNametags();
                        setCustomNametags(remaining);
                        if (readSelectedId() === partner.id) persistSelection(remaining[0]?.id ?? DEFAULT_CARD_ID);
                      } catch (error) {
                        console.error(error);
                      }
                    }}
                    aria-label={`Delete ${partner.title}`}
                    className="absolute bottom-0 left-0 right-0 h-[20%] bg-red-600/90 backdrop-blur-sm text-white font-medium tracking-[0.2em] uppercase text-xs opacity-0 group-hover:opacity-100 transition-opacity duration-300 flex items-center justify-center z-20"
                    style={{ fontFamily: "'ClashDisplay', sans-serif" }}
                  >
                    Delete
                  </button>
                )}

                {/* Active Accent if selected */}
                {isSelected && (
                  <>
                    <div className="absolute inset-0 pointer-events-none z-0 overflow-hidden">
                      {(() => {
                        const glow = getCardGlow(partner.id);
                        return (
                          <>
                            {/* Unified Glow for All Nametags */}
                            <div className="absolute -bottom-[50%] -left-[20%] right-[20%] w-[140%] h-[80%] blur-[70px]" style={{ backgroundImage: `radial-gradient(ellipse at center, ${glow.c1} 0%, transparent 70%)` }} />
                            <div className="absolute -bottom-[40%] -left-[10%] right-[10%] w-[120%] h-[60%] blur-[60px]" style={{ backgroundImage: `radial-gradient(ellipse at center, ${glow.c2} 0%, transparent 70%)` }} />
                            <div className="absolute -bottom-[20%] left-[0%] right-[20%] w-[100%] h-[50%] blur-[47px]" style={{ backgroundImage: `radial-gradient(ellipse at center, ${glow.c3} 0%, transparent 70%)` }} />
                            <div className="absolute -bottom-[10%] left-[10%] right-[10%] w-[80%] h-[30%] opacity-30 blur-[30px] mix-blend-screen" style={{ backgroundImage: `radial-gradient(ellipse at center, ${glow.c4} 0%, transparent 70%)` }} />
                          </>
                        );
                      })()}
                    </div>
                    <div className="absolute inset-0 border-[2px] border-white shadow-[0_0_12px_rgba(255,255,255,0.7),inset_0_0_12px_rgba(255,255,255,0.3)] z-10 pointer-events-none" />
                  </>
                )}
              </div>
            );
          })}

          <div className="-translate-x-1/2 -bottom-px pointer-events-none absolute left-1/2 w-screen border-b border-white/10" />
        </div>

        {/* Page markers: without them a design on a later page looks missing. */}
        {totalPages > 1 && (
          <div className="mt-6 flex items-center justify-center gap-2">
            {Array.from({ length: totalPages }).map((_, page) => (
              <button
                key={page}
                onClick={() => {
                  setCurrentPage(page);
                  try { new Audio('/select.mp3').play(); } catch (e) {}
                }}
                aria-label={`Show nametags page ${page + 1} of ${totalPages}`}
                aria-current={page === currentPage ? 'true' : undefined}
                className={`h-[3px] rounded-full transition-all duration-200 ${
                  page === currentPage
                    ? 'w-8 bg-white shadow-[0_0_10px_rgba(255,255,255,0.6)]'
                    : 'w-4 bg-zinc-700 hover:bg-zinc-500'
                }`}
              />
            ))}
          </div>
        )}
      </div>
      {customPageOverlay}
    </div>
  );
};
