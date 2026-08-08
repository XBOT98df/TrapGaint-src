import { useEffect, useMemo, useState } from "react";
import { Drawer, DrawerContent } from "@/components/ui/drawer";
import { Button } from "@/components/ui/button";
import { 
  LogOut, FolderOpen, Search, ShieldCheck, Gamepad2, Settings, 
  HardDrive, Bell, MessageSquare, Lock, X, Monitor, Eye, 
  Square, CheckSquare
} from "lucide-react";
import { launcher, type AuthAccount } from "@/lib/launcher";
import { formatPlaytimeTotal, getWeeklyPlaytimeStats } from "@/lib/playtimeTracker";
import dragonLogo from "@assets/generated_images/new-dragon.png";

const STEVE_HEAD = "https://mc-heads.net/avatar/MHF_Steve/64";

/** Resolve the best head lookup id for mc-heads (skin_username for offline skins). */
function getHeadLookupId(account: AuthAccount): string {
  if (account.is_offline) {
    return (account.skin_username || account.username || "MHF_Steve").trim();
  }
  return (account.uuid || account.username || "MHF_Steve").trim();
}

/** Build a cache-busted mc-heads avatar URL for the account's real skin. */
function getAccountHeadUrl(account: AuthAccount, size: number, revision = 0): string {
  const id = getHeadLookupId(account);
  return `https://mc-heads.net/avatar/${encodeURIComponent(id)}/${size}?v=${revision}`;
}

/**
 * Crop the front face (+ hat overlay) from a full Minecraft skin PNG.
 * Used when a custom/local skin is available so settings shows the real head
 * instead of a default Steve render.
 */
function skinTextureToHeadDataUrl(src: string): Promise<string> {
  return new Promise((resolve, reject) => {
    const img = new Image();
    img.crossOrigin = "anonymous";
    img.onload = () => {
      try {
        const size = 64;
        const canvas = document.createElement("canvas");
        canvas.width = size;
        canvas.height = size;
        const ctx = canvas.getContext("2d");
        if (!ctx) {
          reject(new Error("Canvas unavailable"));
          return;
        }
        ctx.imageSmoothingEnabled = false;
        // Face (8x8 at 8,8 on 64x64 skin)
        ctx.drawImage(img, 8, 8, 8, 8, 0, 0, size, size);
        // Hat overlay (8x8 at 40,8)
        ctx.drawImage(img, 40, 8, 8, 8, 0, 0, size, size);
        resolve(canvas.toDataURL("image/png"));
      } catch (err) {
        reject(err);
      }
    };
    img.onerror = () => reject(new Error("Failed to load skin texture"));
    img.src = src;
  });
}

interface AccountDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  account: AuthAccount | null;
}

// Shared with client/src/lib/launcher.ts, which reads these at launch time.
export const GAME_SETTINGS_KEYS = {
  memory: "trapgaint_memory_mb",
  width: "trapgaint_res_width",
  height: "trapgaint_res_height",
} as const;

function readStoredNumber(
  key: string,
  fallback: number,
  min: number,
  max: number
): number {
  try {
    const raw = localStorage.getItem(key);
    if (raw === null) return fallback;
    const parsed = Number(raw);
    if (!Number.isFinite(parsed)) return fallback;
    return Math.min(max, Math.max(min, Math.round(parsed)));
  } catch {
    return fallback;
  }
}

export function AccountDialog({ open, onOpenChange, account }: AccountDialogProps) {
  const [activeTab, setActiveTab] = useState("game");
  const [isLoggingOut, setIsLoggingOut] = useState(false);
  const [localAccount, setLocalAccount] = useState<AuthAccount | null>(account);
  const [skinRevision, setSkinRevision] = useState(0);
  const [localHeadUrl, setLocalHeadUrl] = useState<string | null>(null);
  const [playtimeStats, setPlaytimeStats] = useState(() =>
    getWeeklyPlaytimeStats(account?.uuid ?? null)
  );

  // Game Settings States. Persisted so a launch picks them up; the slider used
  // to be display-only while the backend always launched with a fixed 4096M.
  const [memoryLimit, setMemoryLimit] = useState(() =>
    readStoredNumber(GAME_SETTINGS_KEYS.memory, 3000, 500, 8100)
  );
  const [resWidth, setResWidth] = useState(() =>
    String(readStoredNumber(GAME_SETTINGS_KEYS.width, 1280, 640, 7680))
  );
  const [resHeight, setResHeight] = useState(() =>
    String(readStoredNumber(GAME_SETTINGS_KEYS.height, 720, 480, 4320))
  );
  const [fullscreen, setFullscreen] = useState(false);
  const [lockAspect, setLockAspect] = useState(false);
  const [ignoreForge, setIgnoreForge] = useState(false);

  // Keep a fresh copy of the account (skin_username can change when user picks a skin)
  useEffect(() => {
    setLocalAccount(account);
  }, [account]);

  // Persist game settings as they change so the next launch uses them without
  // needing a save button. Values are re-clamped on read at launch time.
  useEffect(() => {
    try {
      localStorage.setItem(GAME_SETTINGS_KEYS.memory, String(memoryLimit));
    } catch {}
  }, [memoryLimit]);

  useEffect(() => {
    const width = Number(resWidth);
    const height = Number(resHeight);
    // Skip mid-edit values: an empty or partial field would persist as garbage.
    if (!Number.isFinite(width) || !Number.isFinite(height)) return;
    if (width < 640 || height < 480) return;
    try {
      localStorage.setItem(GAME_SETTINGS_KEYS.width, String(Math.round(width)));
      localStorage.setItem(GAME_SETTINGS_KEYS.height, String(Math.round(height)));
    } catch {}
  }, [resWidth, resHeight]);

  useEffect(() => {
    if (!open) return;

    let cancelled = false;

    const refreshAccount = async () => {
      try {
        const backendAccount = await launcher.getActiveAccount();
        if (!cancelled && backendAccount) {
          setLocalAccount(backendAccount);
          setSkinRevision((r) => r + 1);
        }
      } catch {
        // Keep prop account if backend refresh fails
      }
    };

    refreshAccount();

    const onAccountUpdated = () => {
      refreshAccount();
      setSkinRevision((r) => r + 1);
    };
    window.addEventListener("accountUpdated", onAccountUpdated);
    return () => {
      cancelled = true;
      window.removeEventListener("accountUpdated", onAccountUpdated);
    };
  }, [open]);

  // Prefer a real head from local/custom skin texture when available
  useEffect(() => {
    if (!open || !localAccount) {
      setLocalHeadUrl(null);
      return;
    }

    let cancelled = false;

    const loadLocalHead = async () => {
      try {
        const { invoke, convertFileSrc } = await import("@tauri-apps/api/core");
        const skins = await invoke<Array<{
          player_name: string;
          skin_path: string;
        }>>("get_all_skins");

        const skinName = (
          localAccount.skin_username ||
          localAccount.username ||
          ""
        ).toLowerCase();

        const match = skins?.find((s) => {
          const name = (s.player_name || "").toLowerCase();
          return (
            name === skinName ||
            name === localAccount.username.toLowerCase() ||
            (!!localAccount.skin_username &&
              name === localAccount.skin_username.toLowerCase())
          );
        });

        if (!match?.skin_path) {
          if (!cancelled) setLocalHeadUrl(null);
          return;
        }

        const fileUrl = convertFileSrc(match.skin_path);
        const headDataUrl = await skinTextureToHeadDataUrl(
          `${fileUrl}${fileUrl.includes("?") ? "&" : "?"}v=${skinRevision}`
        );
        if (!cancelled) setLocalHeadUrl(headDataUrl);
      } catch {
        // Not in Tauri or no local skin — fall back to mc-heads
        if (!cancelled) setLocalHeadUrl(null);
      }
    };

    loadLocalHead();
    return () => {
      cancelled = true;
    };
  }, [open, localAccount, skinRevision]);

  const headUrl = useMemo(() => {
    if (!localAccount) return STEVE_HEAD;
    if (localHeadUrl) return localHeadUrl;
    return getAccountHeadUrl(localAccount, 64, skinRevision);
  }, [localAccount, localHeadUrl, skinRevision]);

  const tabHeadUrl = useMemo(() => {
    if (!localAccount) return STEVE_HEAD;
    if (localHeadUrl) return localHeadUrl;
    return getAccountHeadUrl(localAccount, 24, skinRevision);
  }, [localAccount, localHeadUrl, skinRevision]);

  useEffect(() => {
    const accountId = localAccount?.uuid ?? account?.uuid ?? null;
    const refresh = () => {
      setPlaytimeStats(getWeeklyPlaytimeStats(accountId));
    };

    refresh();
    if (!open || !accountId) return;

    const intervalId = window.setInterval(refresh, 1000);
    return () => window.clearInterval(intervalId);
  }, [open, localAccount?.uuid, account?.uuid]);
  const handleLogout = async () => {
    const target = localAccount || account;
    if (!target) return;
    setIsLoggingOut(true);
    try {
      const { clearSession } = await import("@/lib/crackedAccountStorage");
      await clearSession();
      const { authManager } = await import("@/lib/auth");
      await authManager.logout();
      await launcher.removeAccount(target.uuid);
      
      localStorage.removeItem('lapetus_preferences');
      localStorage.removeItem('lapetus_oder_id');
      localStorage.removeItem('lapetus_username');
      localStorage.removeItem('lapetus_performance_mode');
      
      onOpenChange(false);
      localStorage.setItem('dragon_skip_startup_once', '1');
      window.location.reload();
    } catch (error) {
      console.error('Failed to logout:', error);
      setIsLoggingOut(false);
    }
  };

  const handleOpenGameLocation = async () => {
    try {
      const { invoke } = await import("@tauri-apps/api/core");
      const minecraftDir = await invoke<string>('get_minecraft_dir');
      await invoke('open_folder', { path: minecraftDir });
    } catch (error) {
      console.error('Failed to open game location:', error);
    }
  };

  const displayAccount = localAccount || account;
  if (!displayAccount) return null;

  const maxDaySeconds = playtimeStats.days.reduce(
    (max, day) => Math.max(max, day.seconds),
    1
  );

  const TABS = [
    { 
      id: 'account', 
      label: 'Account', 
      icon: <img 
        key={`tab-head-${skinRevision}-${getHeadLookupId(displayAccount)}`}
        src={tabHeadUrl}
        alt="Head" 
        className="w-5 h-5 rounded-sm object-cover pixelated" 
        style={{ imageRendering: "pixelated" }}
        onError={(e) => {
          if (!e.currentTarget.src.includes("MHF_Steve")) {
            e.currentTarget.src = "https://mc-heads.net/avatar/MHF_Steve/24";
          }
        }} 
      /> 
    },
    { id: 'game', label: 'Game', icon: <Gamepad2 className="w-5 h-5 text-[#8dc85b]" /> },
  ];

  return (
    <Drawer open={open} onOpenChange={onOpenChange}>
      <DrawerContent 
        className="max-w-[950px] mx-auto p-0 border border-white/10 bg-[#0a0a0c] overflow-hidden [&>button]:hidden [&>div:first-child]:hidden shadow-2xl h-[560px] flex flex-row text-zinc-200 !rounded-t-[24px] !rounded-b-none" 
        style={{ fontFamily: "'Inter', sans-serif", fontVariantNumeric: "slashed-zero" }}
      >
        
        {/* Sidebar */}
        <div className="w-[280px] bg-black flex flex-col p-5 border-r border-white/5 relative">
          
          {/* Navigation */}
          <div className="flex flex-col gap-1">
            {TABS.map(tab => (
              <button
                key={tab.id}
                onClick={() => setActiveTab(tab.id)}
                className={`flex items-center gap-3 px-4 py-3 rounded-lg transition-all duration-200 text-sm font-medium ${
                  activeTab === tab.id 
                    ? 'bg-[#2f313a] text-white shadow-sm' 
                    : 'text-zinc-400 hover:bg-[#26272e] hover:text-zinc-200'
                }`}
              >
                {tab.icon}
                {tab.label}
              </button>
            ))}
          </div>

        </div>

        {/* Content Area */}
        <div className="flex-1 flex flex-col relative bg-black">
          {/* Header */}
          <div className="flex items-center justify-between p-8 pb-4">
            <h2 className="text-2xl font-bold text-white tracking-tight">
              {TABS.find(t => t.id === activeTab)?.label} Settings
            </h2>
            <button 
              onClick={() => onOpenChange(false)}
              className="text-zinc-500 hover:text-white transition-colors p-2"
            >
              <X className="w-5 h-5" />
            </button>
          </div>

          <div className="flex-1 overflow-y-auto px-8 pb-8 custom-scrollbar">
            
            {/* --- GAME TAB --- */}
            {activeTab === 'game' && (
              <div className="space-y-12 mt-4 max-w-2xl">
                
                {/* Allocated Memory */}
                <div className="space-y-4">
                  <div className="flex items-center gap-2 text-zinc-300">
                    <Lock className="w-4 h-4" />
                    <h3 className="font-semibold text-sm">Allocated Memory</h3>
                  </div>
                  <p className="text-[13px] text-zinc-500 font-medium">How much memory should we allocate to the game instance</p>
                  
                  <div className="flex items-center gap-4 mt-6">
                    <div className="flex items-center gap-2 bg-[#1e1f26] border border-white/5 px-4 py-2 rounded-md">
                      <Lock className="w-3.5 h-3.5 text-zinc-500" />
                      <span className="text-sm font-semibold text-white">{(memoryLimit / 1000).toFixed(1)} GB</span>
                      <span className="text-xs text-zinc-500">~8.1 GB</span>
                    </div>
                    <span className="text-xs text-zinc-500 font-medium">You have 5.1 GB free to allocate.</span>
                  </div>

                  <div className="relative pt-6 pb-2">
                    <input 
                      type="range" 
                      min="500" 
                      max="8100" 
                      step="100"
                      value={memoryLimit}
                      onChange={(e) => setMemoryLimit(Number(e.target.value))}
                      className="w-full h-1.5 bg-[#26272e] rounded-full appearance-none cursor-pointer outline-none slider-thumb"
                      style={{
                        background: `linear-gradient(to right, #6366f1 0%, #6366f1 ${(memoryLimit - 500) / (8100 - 500) * 100}%, #26272e ${(memoryLimit - 500) / (8100 - 500) * 100}%, #26272e 100%)`
                      }}
                    />
                    <div className="flex justify-between mt-2 text-[11px] font-medium text-zinc-500">
                      <span>500 MB</span>
                      <span>8.1 GB</span>
                    </div>
                  </div>
                  <style>{`
                    .slider-thumb::-webkit-slider-thumb {
                      appearance: none;
                      width: 16px;
                      height: 16px;
                      border-radius: 50%;
                      background: white;
                      cursor: pointer;
                      box-shadow: 0 0 10px rgba(0,0,0,0.5);
                    }
                  `}</style>
                </div>

                {/* Game Resolution */}
                <div className="space-y-4">
                  <div className="flex items-center gap-2 text-zinc-300">
                    <Monitor className="w-4 h-4" />
                    <h3 className="font-semibold text-sm">Game Resolution</h3>
                  </div>
                  <p className="text-[13px] text-zinc-500 font-medium">Set the resolution of the game instance</p>
                  
                  <div className="flex items-center gap-4 mt-6">
                    <div className="flex items-center bg-[#1e1f26] border border-white/5 rounded-md p-1.5">
                      <div className="flex items-center px-3">
                        <span className="text-xs text-zinc-500 font-medium mr-2">W</span>
                        <input 
                          type="text" 
                          value={resWidth}
                          onChange={(e) => setResWidth(e.target.value)}
                          className="w-12 bg-transparent text-sm font-semibold text-white focus:outline-none"
                        />
                      </div>
                      <X className="w-3.5 h-3.5 text-zinc-600" />
                      <div className="flex items-center px-3">
                        <span className="text-xs text-zinc-500 font-medium mr-2">H</span>
                        <input 
                          type="text" 
                          value={resHeight}
                          onChange={(e) => setResHeight(e.target.value)}
                          className="w-12 bg-transparent text-sm font-semibold text-white focus:outline-none"
                        />
                      </div>
                    </div>
                  </div>
                </div>

              </div>
            )}

            {/* --- ACCOUNT TAB (Preserving original functionality) --- */}
            {activeTab === 'account' && (
              <div className="space-y-8 mt-4 max-w-2xl">
                <div className="p-6 bg-[#1e1f26] rounded-xl border border-white/5">
                  <div className="flex items-center gap-6">
                    <img 
                      key={`account-head-${skinRevision}-${getHeadLookupId(displayAccount)}`}
                      src={headUrl}
                      alt={displayAccount.username}
                      className="w-16 h-16 rounded-xl object-cover shadow-lg"
                      style={{ imageRendering: "pixelated" }}
                      onError={(e) => {
                        // Fall back to mc-heads with skin_username, then Steve
                        const fallbackId = getHeadLookupId(displayAccount);
                        const fallback = `https://mc-heads.net/avatar/${encodeURIComponent(fallbackId)}/64`;
                        if (e.currentTarget.src !== fallback && !e.currentTarget.src.includes("MHF_Steve")) {
                          e.currentTarget.src = fallback;
                        } else if (!e.currentTarget.src.includes("MHF_Steve")) {
                          e.currentTarget.src = STEVE_HEAD;
                        }
                      }}
                    />
                    <div className="flex-1">
                      <h3 className="text-xl font-bold text-white mb-1">{displayAccount.username}</h3>
                      <p className="text-sm font-medium text-zinc-500">
                        {displayAccount.is_offline ? "Offline Mode" : "Microsoft Account"}
                      </p>
                    </div>
                  </div>
                </div>

                <div className="space-y-4">
                  <h3 className="font-semibold text-sm text-zinc-300">Playtime This Week</h3>
                  <div className="relative p-6 bg-[#111] rounded-3xl border border-white/5 overflow-hidden shadow-2xl pb-8">
                    {/* Top Labels */}
                    <div className="flex items-center justify-between">
                      <span className="text-white font-medium text-lg tracking-wide">Playtime Stats</span>
                      <Gamepad2 className="w-6 h-6 text-white/20" />
                    </div>

                    {/* Central Balance */}
                    <div className="flex flex-col items-center mt-8 mb-16">
                      <span className="text-zinc-400 text-sm font-medium mb-1">Total Playtime</span>
                      <div className="flex items-start justify-center">
                        <span className="text-zinc-500 text-3xl mt-3 mr-2 font-light">T</span>
                        <span className="text-white font-medium text-7xl tracking-tighter">
                          {playtimeStats.totalSeconds === 0 ? "0" : (playtimeStats.totalSeconds / 3600).toFixed(1).replace('.0', '')}
                        </span>
                        <span className="text-zinc-500 text-3xl mt-auto mb-2 ml-1 font-light">h</span>
                      </div>
                      {playtimeStats.isLive && (
                        <span className="text-emerald-400 font-semibold text-sm mt-3 flex items-center gap-2">
                          <span className="w-2 h-2 rounded-full bg-emerald-400 animate-pulse shadow-[0_0_8px_rgba(52,211,153,0.8)]"></span>
                          Live
                        </span>
                      )}
                    </div>

                    {/* Segmented Bar Chart */}
                    <div className="relative h-16 w-full flex items-end justify-center gap-[3px]">
                      {(() => {
                        const colors = [
                          'bg-[#ccff00]', // Lime Green
                          'bg-[#ffb3c6]', // Pink
                          'bg-[#c4a6ff]', // Light Purple
                          'bg-[#8c66ff]', // Purple
                          'bg-[#ffd966]', // Yellow/Orange
                          'bg-[#ff9966]', // Orange
                          'bg-[#333333]'  // Dark Grey
                        ];
                        
                        // Default empty state if no playtime
                        if (playtimeStats.totalSeconds === 0) {
                           return Array.from({length: 40}).map((_, i) => (
                             <div key={i} className="w-[6px] h-12 bg-white/5 rounded-full" />
                           ));
                        }

                        let elements = [];
                        playtimeStats.days.forEach((day, index) => {
                          const percent = day.seconds / playtimeStats.totalSeconds;
                          // number of bars based on percent (out of 40 total bars)
                          const bars = Math.max(0, Math.round(percent * 40));
                          if (bars > 0) {
                            elements.push(
                              <div key={day.dateKey} className="relative flex items-end gap-[3px] group cursor-default">
                                {/* Floating Label */}
                                <div className={`absolute -top-7 left-1/2 -translate-x-1/2 px-2 py-0.5 rounded-full ${colors[index]} text-black text-[10px] font-bold opacity-100 transition-opacity whitespace-nowrap z-10 shadow-lg`}>
                                  {day.label}
                                </div>
                                {/* Value Overlay */}
                                <div className="absolute bottom-2 left-1/2 -translate-x-1/2 px-2 py-0.5 rounded-full bg-black/80 text-white text-[9px] font-bold opacity-100 transition-opacity whitespace-nowrap z-10 backdrop-blur-md border border-white/10">
                                  {(day.seconds / 3600).toFixed(1).replace('.0', '')}h
                                </div>
                                {/* The Bars */}
                                {Array.from({length: bars}).map((_, i) => (
                                  <div key={i} className={`w-[6px] h-16 ${colors[index]} rounded-full transition-transform hover:scale-y-105 origin-bottom`} />
                                ))}
                              </div>
                            );
                          }
                        });
                        return elements;
                      })()}
                    </div>
                  </div>
                </div>

                <div className="space-y-4">
                  <h3 className="font-semibold text-sm text-zinc-300">Actions</h3>
                  <div className="flex gap-4">
                    <Button
                      onClick={handleOpenGameLocation}
                      className="bg-transparent hover:bg-white/5 text-white border border-white/20 flex-1 h-11 rounded-full"
                    >
                      <FolderOpen className="w-4 h-4 mr-2" />
                      Open Game Location
                    </Button>
                    <Button
                      onClick={handleLogout}
                      disabled={isLoggingOut}
                      className="bg-transparent hover:bg-red-500/10 text-red-400 border border-red-500/20 flex-1 h-11 rounded-full"
                    >
                      <LogOut className="w-4 h-4 mr-2" />
                      {isLoggingOut ? "Logging out..." : "Logout"}
                    </Button>
                  </div>
                </div>
              </div>
            )}



          </div>
        </div>
      </DrawerContent>
    </Drawer>
  );
};
