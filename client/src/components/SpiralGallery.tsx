import React, { useState } from 'react';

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
  }
];

export const SpiralGallery: React.FC<SpiralGalleryProps> = () => {
  const [currentPage, setCurrentPage] = useState(0);
  const [selectedPartnerId, setSelectedPartnerId] = useState<string | null>(() => {
    try {
      return localStorage.getItem('trapgaint_nametag_id') || "nametag-dragon";
    } catch {
      return "nametag-dragon";
    }
  });

  const itemsPerPage = 4;
  const totalPages = Math.ceil(PARTNERSHIPS_DATA.length / itemsPerPage);
  const pageItems = PARTNERSHIPS_DATA.slice(currentPage * itemsPerPage, (currentPage + 1) * itemsPerPage);

  return (
    <div className="absolute inset-0 flex items-center justify-center p-8 overflow-hidden z-10 bg-[#09090b]">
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
          <p
            className="text-zinc-400/90 text-sm md:text-base font-extralight tracking-widest max-w-md mx-auto"
            style={{ fontFamily: "'ClashDisplay', sans-serif", fontWeight: 200 }}
          >
            Select an exclusive nametag design to customize your appearance
          </p>
        </div>

        {/* Fontshare/Indian Type Foundry Inspired Minimalist Grid Container */}
        <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 border border-zinc-800 bg-black rounded-2xl overflow-hidden shadow-2xl">
          {pageItems.map((partner, index) => {
            const isSelected = selectedPartnerId === partner.id;
            return (
              <div
                key={partner.id}
                onClick={() => {
                  setSelectedPartnerId(partner.id);
                  try { localStorage.setItem('trapgaint_nametag_id', partner.id); } catch (e) {}
                  try { new Audio('/select.mp3').play(); } catch (e) {}
                }}
                className={`flex flex-col justify-between min-h-[380px] cursor-pointer transition-colors duration-200 relative p-6 ${
                  index !== pageItems.length - 1 ? 'lg:border-r border-b sm:border-b-0 border-zinc-800' : ''
                } ${
                  index % 2 === 0 ? 'sm:border-r border-zinc-800 lg:border-r' : ''
                } ${
                  isSelected 
                    ? 'bg-[#18181c] text-white' 
                    : 'bg-black text-zinc-300 hover:bg-[#0f0f12]'
                }`}
              >
                {/* Top Header inside Column matching Satoshi / Clash Display top bar */}
                <div className="flex items-center justify-center text-sm font-light tracking-wider">
                  <div 
                    className={`text-base font-light tracking-wide ${isSelected ? 'text-white' : 'text-zinc-300'}`}
                    style={{ fontFamily: "'ClashDisplay', sans-serif", fontWeight: 300 }}
                  >
                    <span>{partner.title}</span>
                  </div>
                </div>

                {/* Center Showcase Area */}
                <div className="flex-1 flex items-center justify-center py-10 my-4">
                  {partner.images ? (
                    <div className="flex items-center justify-center gap-3">
                      {partner.images.map((img, idx) => (
                        <React.Fragment key={idx}>
                          <img 
                            src={img} 
                            alt={partner.title} 
                            className={`drop-shadow-[0_20px_30px_rgba(0,0,0,0.8)] object-contain transition-transform duration-500 hover:scale-110 ${
                              img.includes('edz.png') ? 'w-24 h-24 rounded-full border border-white/20 object-cover' : 'w-24 h-auto'
                            }`} 
                          />
                          {idx === 0 && <span className="text-white/40 text-xl font-light">X</span>}
                        </React.Fragment>
                      ))}
                    </div>
                  ) : (
                    <img 
                      src={partner.image} 
                      alt={partner.title} 
                      className="max-w-[200px] max-h-[180px] w-auto h-auto object-contain drop-shadow-[0_20px_30px_rgba(0,0,0,0.8)] transition-transform duration-500 hover:scale-110" 
                    />
                  )}
                </div>

                {/* Bottom Attribution matching By Indian Type Foundry */}
                <div 
                  className={`text-[11px] font-extralight tracking-widest text-center ${isSelected ? 'text-zinc-400' : 'text-zinc-600'}`}
                  style={{ fontFamily: "'ClashDisplay', sans-serif", fontWeight: 200 }}
                >
                  By TrapGaint Studio
                </div>

                {/* Active Top Border / Accent if selected */}
                {isSelected && (
                  <div className="absolute top-0 left-0 right-0 h-[2px] bg-white shadow-[0_0_12px_rgba(255,255,255,0.7)]" />
                )}
              </div>
            );
          })}
        </div>
      </div>
    </div>
  );
};


