import React, { useCallback, type WheelEvent as ReactWheelEvent } from 'react';
import { Plus } from "lucide-react";
import { CapeViewer } from "@/components/CapeViewer";

export interface CapeItem {
  index: number;
  name: string;
  image: string;
}

interface CapeGalleryProps {
  capes: CapeItem[];
  selectedCapeIndex: number;
  onSelectCape: (index: number) => void;
  activeWKey?: boolean;
  activeSKey?: boolean;
  currentPage: number;
  setCurrentPage: (page: number) => void;
  totalPages: number;
}

const ITEMS_PER_PAGE = 3;

export const CapeGallery: React.FC<CapeGalleryProps> = ({
  capes,
  selectedCapeIndex,
  onSelectCape,
  activeWKey = false,
  activeSKey = false,
  currentPage,
  setCurrentPage,
  totalPages,
}) => {
  const handleWheel = useCallback((event: ReactWheelEvent<HTMLDivElement>) => {
    if (event.deltaY > 0) {
      setCurrentPage(Math.min(totalPages - 1, currentPage + 1));
    } else if (event.deltaY < 0) {
      setCurrentPage(Math.max(0, currentPage - 1));
    }
  }, [currentPage, totalPages, setCurrentPage]);

  const pageItems = capes.slice(currentPage * ITEMS_PER_PAGE, (currentPage + 1) * ITEMS_PER_PAGE);

  return (
    <div className="absolute inset-0 flex items-center justify-center p-8 overflow-hidden z-10" onWheelCapture={handleWheel}>
      {/* Background is handled by Launcher for the skins tab usually, but let's add it if needed. 
          Actually, we can just leave the background to the parent to match the 'Skins' tab, 
          or if the user wants the exact same 'card grid' UI, we just render the grid itself. 
          Wait, the user said "now for capes skin also" right after we did the grid and Jujutsu glow. */}
      
      {/* W (Backward/Left) Button */}
      <button 
        onClick={() => {
          setCurrentPage(Math.max(0, currentPage - 1));
          try { new Audio('/select.mp3').play(); } catch (e) {}
        }}
        className={`absolute left-8 top-[58%] -translate-y-1/2 z-[100] p-4 transition-all duration-150 shrink-0 ${activeWKey ? 'scale-95 brightness-75' : 'hover:scale-110 active:scale-95'}`}
      >
        <img src="/Wkeu.png" alt="W Key Backward" className="w-48 h-48 drop-shadow-2xl object-contain" />
      </button>

      {/* S (Forward/Right) Button */}
      <button 
        onClick={() => {
          setCurrentPage(Math.min(totalPages - 1, currentPage + 1));
          try { new Audio('/select.mp3').play(); } catch (e) {}
        }}
        className={`absolute right-8 top-[58%] -translate-y-1/2 z-[100] p-4 transition-all duration-150 shrink-0 ${activeSKey ? 'scale-95 brightness-75' : 'hover:scale-110 active:scale-95'}`}
      >
        <img src="/Skeu.png" alt="S Key Forward" className="w-48 h-48 drop-shadow-2xl object-contain" />
      </button>

      {/* Centered Container */}
      <div className="max-w-6xl w-full relative z-20">
        <div className="text-center mb-10">
          <h2
            className="text-5xl md:text-6xl font-extralight text-white tracking-wider leading-none mb-3"
            style={{
              fontFamily: "'ClashDisplay', sans-serif",
              textShadow: '0 0 40px rgba(255,255,255,0.12), 0 2px 24px rgba(0,0,0,0.55)',
              letterSpacing: '0.08em',
              fontWeight: 200,
            }}
          >
            Capes
            <span className="block md:inline md:ml-3 bg-gradient-to-r from-white via-amber-100 to-white/70 bg-clip-text text-transparent font-extralight">
              only
            </span>
          </h2>
        </div>

        {/* Wireframe Grid Container */}
        <div className="relative grid grid-cols-1 border-x border-white/10 md:grid-cols-3 max-w-6xl mx-auto w-full">
          <div className="-translate-x-1/2 -top-px pointer-events-none absolute left-1/2 w-screen border-t border-white/10" />

          {pageItems.map((cape, index) => {
            const isSelected = selectedCapeIndex === cape.index;
            const borderClasses = `
              ${index < 2 ? 'border-b md:border-b-0 md:border-r' : ''} 
              border-white/10
            `;

            return (
              <div
                key={index}
                onClick={() => onSelectCape(cape.index)}
                className={`relative flex flex-col justify-between min-h-[380px] cursor-pointer transition-colors duration-200 p-6 pb-0 group overflow-hidden ${borderClasses} ${
                  isSelected 
                    ? 'bg-transparent text-white' 
                    : 'bg-transparent text-zinc-300 hover:bg-white/5'
                }`}
              >
                {/* Plus icons for grid intersections */}
                {index < 2 && (
                  <Plus className="-right-[12.5px] -bottom-[12.5px] absolute z-10 size-6 text-white/20 md:hidden" strokeWidth={1} />
                )}
                {index < 2 && (
                  <Plus className="-right-[12.5px] -top-[12.5px] absolute z-10 size-6 text-white/20 hidden md:block" strokeWidth={1} />
                )}
                {index < 2 && (
                  <Plus className="-right-[12.5px] -bottom-[12.5px] absolute z-10 size-6 text-white/20 hidden md:block" strokeWidth={1} />
                )}

                {/* Top Header inside Column */}
                <div className="relative z-10 flex flex-col items-center justify-center text-sm font-light tracking-wider space-y-1 -mt-2">
                  <div 
                    className={`text-base font-light tracking-wide ${isSelected ? 'text-white' : 'text-zinc-300'}`}
                    style={{ fontFamily: "'ClashDisplay', sans-serif", fontWeight: 300 }}
                  >
                    <span>{cape.name}</span>
                  </div>
                  <div
                    className="text-[11px] font-extralight tracking-widest text-center text-white"
                    style={{ fontFamily: "'ClashDisplay', sans-serif", fontWeight: 200 }}
                  >
                    By TrapGaint Studio
                  </div>
                </div>

                {/* Center Showcase Area */}
                <div className="relative z-10 flex-1 flex items-end justify-center pt-8 mt-2 overflow-hidden">
                  <div className="flex items-end justify-center transition-transform duration-300 group-hover:scale-[1.12] scale-[1.1] origin-bottom translate-y-[2px]">
                    <CapeViewer
                      capeUrl={cape.image}
                      width={180}
                      height={288}
                      className="w-auto h-auto max-h-[290px] object-contain object-bottom"
                    />
                  </div>
                </div>

                {/* Active Accent if selected (Light Blue Glow) */}
                {isSelected && (
                  <>
                    <div className="absolute inset-0 pointer-events-none z-0 overflow-hidden">
                      <div className="absolute -bottom-[50%] -left-[20%] right-[20%] w-[140%] h-[80%] blur-[70px]" style={{ backgroundImage: `radial-gradient(ellipse at center, #a855f788 0%, transparent 70%)` }} />
                      <div className="absolute -bottom-[40%] -left-[10%] right-[10%] w-[120%] h-[60%] blur-[60px]" style={{ backgroundImage: `radial-gradient(ellipse at center, #a855f7aa 0%, transparent 70%)` }} />
                      <div className="absolute -bottom-[20%] left-[0%] right-[20%] w-[100%] h-[50%] blur-[47px]" style={{ backgroundImage: `radial-gradient(ellipse at center, #c084fccc 0%, transparent 70%)` }} />
                      <div className="absolute -bottom-[10%] left-[10%] right-[10%] w-[80%] h-[30%] opacity-30 blur-[30px] mix-blend-screen" style={{ backgroundImage: `radial-gradient(ellipse at center, #ffffff 0%, transparent 70%)` }} />
                    </div>
                    <div className="absolute inset-0 border-[2px] border-white shadow-[0_0_12px_rgba(168,85,247,0.7),inset_0_0_12px_rgba(168,85,247,0.3)] z-10 pointer-events-none" />
                  </>
                )}
              </div>
            );
          })}

          {/* Empty placeholders if less than ITEMS_PER_PAGE items */}
          {Array.from({ length: Math.max(0, ITEMS_PER_PAGE - pageItems.length) }).map((_, idx) => {
            const index = pageItems.length + idx;
            const borderClasses = `
              ${index < 2 ? 'border-b md:border-b-0 md:border-r' : ''} 
              border-white/10
            `;
            return (
              <div key={`empty-${idx}`} className={`relative min-h-[380px] p-6 ${borderClasses}`}>
                {index < 2 && (
                  <Plus className="-right-[12.5px] -bottom-[12.5px] absolute z-10 size-6 text-white/20 md:hidden" strokeWidth={1} />
                )}
                {index < 2 && (
                  <Plus className="-right-[12.5px] -top-[12.5px] absolute z-10 size-6 text-white/20 hidden md:block" strokeWidth={1} />
                )}
                {index < 2 && (
                  <Plus className="-right-[12.5px] -bottom-[12.5px] absolute z-10 size-6 text-white/20 hidden md:block" strokeWidth={1} />
                )}
              </div>
            );
          })}

          <div className="-translate-x-1/2 -bottom-px pointer-events-none absolute left-1/2 w-screen border-b border-white/10" />
        </div>
        
        {/* Dash Pagination */}
        {totalPages > 1 && (
          <div className="flex items-center justify-center gap-2 mt-6">
            {(() => {
              const start = Math.floor(currentPage / 3) * 3;
              const visiblePages = Array.from({ length: totalPages }).map((_, i) => i).filter(i => i >= start && i < start + 3);
              return visiblePages.map((pageIndex) => (
                <button
                  key={pageIndex}
                  onClick={() => setCurrentPage(pageIndex)}
                  className={`h-[3px] rounded-full transition-all duration-200 ${
                    currentPage === pageIndex
                      ? 'w-8 bg-white shadow-[0_0_10px_rgba(255,255,255,0.6)]'
                      : 'w-4 bg-white/40 hover:bg-white/60'
                  }`}
                />
              ));
            })()}
          </div>
        )}
      </div>
    </div>
  );
};
