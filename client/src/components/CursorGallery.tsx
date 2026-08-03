import React, { useState, useCallback, type WheelEvent as ReactWheelEvent } from 'react';
import { Plus } from "lucide-react";

interface CursorGalleryProps {
  equippedCursor: number | null;
  setEquippedCursor: (id: number) => void;
  activeWKey?: boolean;
  activeSKey?: boolean;
}

const ALL_CURSORS = [
  { id: 1, title: 'Netherite Frame', color: '#98f576', cursor1: '/netherite-frame-0.png', cursor2: null },
  { id: 2, title: 'Jujutsu', color: '#f576a3', cursor1: '/jujutsu-cursor.png', cursor2: '/jujutsu-pointer.png' },
  { id: 3, title: 'Demon Slayer', color: '#76b5f5', cursor1: '/demon-slayer-cursor.png', cursor2: '/demon-slayer-pointer.png' },
  { id: 4, title: 'Fifa', color: '#ffc745', cursor1: '/fifa-cursor.png', cursor2: '/fifa-pointer.png' },
  { id: 5, title: 'Hollow Knight', color: '#a9a3b8', cursor1: '/hollow-knight-cursor.png', cursor2: '/hollow-knight-pointer.png' },
  { id: 6, title: 'Preppy Pink', color: '#f576e2', cursor1: '/preppy-pink-cursor.png', cursor2: '/preppy-pink-pointer.png' },
  { id: 7, title: 'Chrome Hearts', color: '#c0c0c0', cursor1: '/chrome-hearts-cursor.png', cursor2: '/chrome-hearts-pointer.png' },
  { id: 8, title: 'Ronaldo', color: '#f5d76e', cursor1: null, cursor2: '/ronaldo-pointer.png' },
  { id: 9, title: 'Heartstealer', color: '#a02c2c', cursor1: '/dungeons-heartstealer-cursor.png', cursor2: '/dungeons-heartstealer-pointer.png' },
  { id: 10, title: 'Sabrewing', color: '#3a8c4a', cursor1: '/dungeons-sabrewing-cursor.png', cursor2: '/dungeons-sabrewing-pointer.png' },
  { id: 11, title: 'Murasama', color: '#dc143c', cursor1: '/murasama-cursor.png', cursor2: '/murasama-pointer.png' },
  { id: 12, title: 'Silksong', color: '#e8b3ff', cursor1: '/silksong-cursor.png', cursor2: '/silksong-pointer.png' },
  { id: 13, title: 'Among Us', color: '#ff4d6d', cursor1: '/among-us-cursor.png', cursor2: '/among-us-pointer.png' },
  { id: 14, title: 'Arsenal', color: '#ef0107', cursor1: '/arsenal-cursor.png', cursor2: '/arsenal-pointer.png' },
  { id: 15, title: 'Plesiosaur', color: '#7fffd4', cursor1: '/plesiosaur-cursor.png', cursor2: '/plesiosaur-pointer.png' },
  { id: 16, title: 'Hello Kitty', color: '#ffb6c1', cursor1: '/hello-kitty-cursor.png', cursor2: '/hello-kitty-pointer.png' },
  { id: 17, title: 'Kson', color: '#ff69b4', cursor1: '/kson-cursor.png', cursor2: '/kson-pointer.png' },
  { id: 18, title: 'Magic Crystals', color: '#9b30ff', cursor1: '/magic-crystals-cursor.png', cursor2: '/magic-crystals-pointer.png' },
  { id: 19, title: 'Man Utd', color: '#da291c', cursor1: '/man-utd-cursor.png', cursor2: '/man-utd-pointer.png' },
  { id: 20, title: 'Lolita', color: '#ffc0cb', cursor1: '/lolita-cursor.png', cursor2: '/lolita-pointer.png' },
  { id: 21, title: 'Pink Transformer', color: '#ff77ff', cursor1: '/pink-transformer-cursor.png', cursor2: '/pink-transformer-pointer.png' },
  { id: 22, title: 'Real Madrid', color: '#fcbf00', cursor1: '/real-madrid-cursor.png', cursor2: '/real-madrid-pointer.png' },
  { id: 23, title: 'Ronaldinho', color: '#1e90ff', cursor1: '/ronaldinho-cursor.png', cursor2: '/ronaldinho-pointer.png' }
];

const ITEMS_PER_PAGE = 3;
const totalPages = Math.ceil(ALL_CURSORS.length / ITEMS_PER_PAGE);

export const CursorGallery: React.FC<CursorGalleryProps> = ({
  equippedCursor,
  setEquippedCursor,
  activeWKey = false,
  activeSKey = false,
}) => {
  const [currentPage, setCurrentPage] = useState(0);

  const handleCursorWheel = useCallback((event: ReactWheelEvent<HTMLDivElement>) => {
    if (event.deltaY > 0) {
      setCurrentPage(prev => Math.min(totalPages - 1, prev + 1));
    } else if (event.deltaY < 0) {
      setCurrentPage(prev => Math.max(0, prev - 1));
    }
  }, []);

  const pageItems = ALL_CURSORS.slice(currentPage * ITEMS_PER_PAGE, (currentPage + 1) * ITEMS_PER_PAGE);

  const selectCard = (id: number) => {
    setEquippedCursor(id);
    localStorage.setItem('dragon_equipped_cursor', id.toString());
    try { new Audio('/select.mp3').play(); } catch (e) {}
  };

  return (
    <div className="absolute inset-0 flex items-center justify-center p-8 overflow-hidden z-10 bg-black" onWheelCapture={handleCursorWheel}>
      {/* Background image made bigger matching instruction */}
      <div 
        className="absolute inset-0 z-0 pointer-events-none opacity-[0.85]" 
        style={{
          backgroundImage: 'url(/misc.jpg)',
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

      {/* W (Backward/Left) Button */}
      <button 
        onClick={() => {
          setCurrentPage(prev => Math.max(0, prev - 1));
          try { new Audio('/select.mp3').play(); } catch (e) {}
        }}
        className={`absolute left-8 top-[58%] -translate-y-1/2 z-[100] p-4 transition-all duration-150 shrink-0 ${activeWKey ? 'scale-95 brightness-75' : 'hover:scale-110 active:scale-95'}`}
      >
        <img src="/Wkeu.png" alt="W Key Backward" className="w-48 h-48 drop-shadow-2xl object-contain" />
      </button>

      {/* S (Forward/Right) Button */}
      <button 
        onClick={() => {
          setCurrentPage(prev => Math.min(totalPages - 1, prev + 1));
          try { new Audio('/select.mp3').play(); } catch (e) {}
        }}
        className={`absolute right-8 top-[58%] -translate-y-1/2 z-[100] p-4 transition-all duration-150 shrink-0 ${activeSKey ? 'scale-95 brightness-75' : 'hover:scale-110 active:scale-95'}`}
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
            Cursors
            <span className="block md:inline md:ml-3 bg-gradient-to-r from-white via-amber-100 to-white/70 bg-clip-text text-transparent font-extralight">
              only
            </span>
          </h2>
        </div>

        {/* Wireframe Grid Container */}
        <div className="relative grid grid-cols-1 border-x border-white/10 md:grid-cols-3 max-w-6xl mx-auto w-full">
          <div className="-translate-x-1/2 -top-px pointer-events-none absolute left-1/2 w-screen border-t border-white/10" />

          {pageItems.map((cursor, index) => {
            const isSelected = equippedCursor === cursor.id;
            const borderClasses = `
              ${index < 2 ? 'border-b md:border-b-0 md:border-r' : ''} 
              border-white/10
            `;

            return (
              <div
                key={cursor.id}
                onClick={() => selectCard(cursor.id)}
                className={`relative flex flex-col justify-between min-h-[380px] cursor-pointer transition-colors duration-200 p-6 group overflow-hidden ${borderClasses} ${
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
                    <span>{cursor.title}</span>
                  </div>
                  <div
                    className="text-[11px] font-extralight tracking-widest text-center text-white"
                    style={{ fontFamily: "'ClashDisplay', sans-serif", fontWeight: 200 }}
                  >
                    By TrapGaint Studio
                  </div>
                </div>

                {/* Center Showcase Area */}
                <div className="relative z-10 flex-1 flex items-center justify-center py-10 my-4">
                  <div className="flex items-center justify-center gap-3 transition-transform duration-300 group-hover:-translate-y-4">
                    {cursor.cursor1 && (
                      <img
                        src={cursor.cursor1}
                        alt={`${cursor.title} Cursor 1`}
                        className="max-w-[140px] max-h-[140px] w-auto h-auto object-contain transition-transform duration-500 hover:scale-110"
                        style={{ imageRendering: 'pixelated' }}
                      />
                    )}
                    {cursor.cursor2 && (
                      <img
                        src={cursor.cursor2}
                        alt={`${cursor.title} Cursor 2`}
                        className="max-w-[140px] max-h-[140px] w-auto h-auto object-contain transition-transform duration-500 hover:scale-110"
                        style={{ imageRendering: 'pixelated' }}
                      />
                    )}
                  </div>
                </div>

                {/* Active Accent if selected */}
                {isSelected && (
                  <>
                    <div className="absolute inset-0 pointer-events-none z-0 overflow-hidden">
                      <div className="absolute -bottom-[50%] -left-[20%] right-[20%] w-[140%] h-[80%] blur-[70px]" style={{ backgroundImage: `radial-gradient(ellipse at center, #f576a388 0%, transparent 70%)` }} />
                      <div className="absolute -bottom-[40%] -left-[10%] right-[10%] w-[120%] h-[60%] blur-[60px]" style={{ backgroundImage: `radial-gradient(ellipse at center, #f576a3aa 0%, transparent 70%)` }} />
                      <div className="absolute -bottom-[20%] left-[0%] right-[20%] w-[100%] h-[50%] blur-[47px]" style={{ backgroundImage: `radial-gradient(ellipse at center, #f576a3cc 0%, transparent 70%)` }} />
                      <div className="absolute -bottom-[10%] left-[10%] right-[10%] w-[80%] h-[30%] opacity-30 blur-[30px] mix-blend-screen" style={{ backgroundImage: `radial-gradient(ellipse at center, #ffffff 0%, transparent 70%)` }} />
                    </div>
                    <div className="absolute inset-0 border-[2px] border-white shadow-[0_0_12px_rgba(255,255,255,0.7),inset_0_0_12px_rgba(255,255,255,0.3)] z-10 pointer-events-none" />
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
