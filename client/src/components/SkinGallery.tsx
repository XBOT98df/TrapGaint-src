import React, { useState, useEffect } from 'react';
import { Plus } from 'lucide-react';

interface Skin {
  id: string;
  name: string;
  author: string;
  downloads: number;
  likes: number;
  imageUrl: string;
  renderUrl: string;
  downloadUrl: string;
  tags: string[];
  model: 'steve' | 'alex';
  uuid?: string; // For NameMC integration
}

interface SkinGalleryProps {
  onSkinSelect: (skin: Skin) => void;
  onRemoveSkin?: () => Promise<void> | void;
  selectedSkin?: Skin | null;
  selectedSkinUsername?: string | null;
  currentPage?: number;
  setCurrentPage?: (page: number) => void;
  totalPages?: number;
}

export const SkinGallery: React.FC<SkinGalleryProps> = ({
  onSkinSelect,
  onRemoveSkin,
  selectedSkin,
  selectedSkinUsername,
  currentPage = 0,
  setCurrentPage,
  totalPages = 10
}) => {
  const [skins, setSkins] = useState<Skin[]>([]);
  const [loading, setLoading] = useState(true);
  const [selectedSkinId, setSelectedSkinId] = useState<string | null>(null);

  const extractSkinUsername = (skin: Skin): string => {
    try {
      const raw = typeof skin.downloadUrl === 'string' ? skin.downloadUrl.split('/').pop() || '' : '';
      return decodeURIComponent(raw).trim();
    } catch {
      return '';
    }
  };

  // Fetch skins from NameMC API
  const fetchSkinsFromNameMC = async (page: number = 0) => {
    try {
      setLoading(true);
      
      // Generate all skins once (not per page)
      if (skins.length === 0) {
        const mockSkinsData = generateMockSkins(0);
        setSkins(mockSkinsData);
      }
      
    } catch (error) {
      console.error('Failed to fetch skins from NameMC:', error);
      // Fallback to mock data
      const mockSkinsData = generateMockSkins(0);
      setSkins(mockSkinsData);
    } finally {
      setLoading(false);
    }
  };

  // Generate mock skins with realistic data structure for NameMC integration
  const generateMockSkins = (page: number): Skin[] => {
    const allUsernames = [
      // Page 0 - Popular YouTubers/Streamers
      'Dream', 'GeorgeNotFound', 'Sapnap', 'BadBoyHalo', 'Skeppy', 'TommyInnit', 
      'Tubbo', 'Ranboo', 'Philza', 'Wilbur', 'Technoblade', 'Nihachu',
      'JackManifoldTV', 'Foolish', 'Punz', 'Awesamdude', 'Callahan', 'Eret',
      'Fundy', 'HBomb94', 'JSchlatt', 'KarlJacobs', 'Quackity', 'ConnorEatsPants',
      'CaptainPuffy', 'Antfrost', 'Seapeekay', 'Michaelmcchill', 'Vikkstar123', 'Lazar',
      'Fresh', 'Mully', 'JoshDub', 'YourNarrator', 'EddieVR', 'Juicy',
      'Smii7y', 'Kryoz', 'BigJigglyPanda', 'Terroriser', 'Vanoss', 'Delirious',
      'Basically', 'Wildcat', 'Nogla', 'Moo', 'Panda', 'Ohm',
      'Cartoonz', 'Squirrel',
      
      // Page 1 - Hermitcraft Members
      'Grian', 'Mumbo', 'Iskall85', 'GoodTimesWithScar', 'BdoubleO100', 'Keralis',
      'Xisuma', 'TangoTek', 'ImpulseSV', 'ZombieCleo', 'Rendog', 'FalseSymmetry',
      'StressMonster101', 'VintageBeef', 'EthosLab', 'DocM77', 'Hypixel', 'Welsknight',
      'JoeHills', 'XBCrafted', 'iJevin', 'Cubfan135', 'PearlescentMoon', 'GeminiTay',
      'Zedaph', 'Tinfoilchef', 'Biffa2001', 'Sl1pg8r', 'Zueljin', 'Jessassin',
      'Monkeyfarm', 'Pungence', 'Generikb', 'Anderzel', 'Arkas', 'Aureylian',
      'BlameTC', 'Baj', 'Dmac', 'Guude', 'JSano', 'Kurtjmac',
      'Mhykol', 'Millbee', 'Nebris', 'OldManWillakers', 'Pakratt', 'PauseUnpause',
      'Pyro', 'Shree', 'Vechs', 'W92Baj',
      
      // Page 2 - Classic Minecraft YouTubers
      'DanTDM', 'PopularMMOs', 'Stampy', 'iBallisticSquid', 'AntVenom', 'SethBling',
      'CaptainSparklez', 'SkyDoesMinecraft', 'JeromeASF', 'BajanCanadian', 'ASFJerome',
      'MinecraftUniverse', 'Ssundee', 'Crainer', 'Lanceypooh', 'PrestonPlayz',
      'MrWoofless', 'Lachlan', 'Vikkstar', 'Craftbattleduty', 'NoahCraftFTW',
      'TBNRfrags', 'Woofless', 'xRpMx13', 'Graser10', 'Straub', 'Kiingtong',
      'Tofuu', 'UnspeakableGaming', 'MooseCraft', 'Shark', 'Favremysabre',
      'RyguyRocky', 'Thinknoodles', 'JellyBean', 'Slogo', 'Kwebbelkop',
      'Jelly', 'Slogoman', 'Aphmau', 'LDShadowLady', 'Yammy', 'GloomyKassie',
      'Stacy', 'Joey', 'Daniel', 'Lizzie', 'Joel', 'Smallishbeans',
      'InTheLittleWood', 'Solidarity', 'Shubble', 'Smajor1995', 'fWhip',
      
      // Page 3 - Speedrunners & PvP Players
      'Illumina', 'Fruitberries', 'TapL', 'Krtzyy', 'Seapeekay', 'HBomb94',
      'Ph1LzA', 'Wisp', 'Boosfer', 'YellowWool', 'Kier', 'Dev', 'Baablu',
      'Silverr', 'Couriway', 'Feinberg', 'Dylqn', 'Benex', 'Cscuile',
      'Cube1337x', 'ElAnalistaDeBits', 'Forsen', 'xQc', 'Mizkif', 'Sodapoppin',
      'Asmongold', 'HasanAbi', 'Ludwig', 'Pokimane', 'Valkyrae', 'Sykkuno',
      'Corpse', 'Toast', 'Scarra', 'LilyPichu', 'Masayoshi', 'Yvonnie',
      'QuarterJade', 'BrookeAB', 'Fuslie', 'Kkatamina', 'Miyoung', 'Tina',
      'Jodi', 'Leslie', 'Janet', 'Aria', 'Wendy', 'Celine', 'Kris', 'John',
      'Peter', 'Ryan', 'Ellum', 'Five0', 'Edison', 'Wendy',
      
      // Page 4+ - Generated unique usernames
      'AlphaWolf', 'BetaShark', 'GammaRay', 'DeltaForce', 'EpsilonStar', 'ZetaWave',
      'EtaStorm', 'ThetaBlaze', 'IotaFrost', 'KappaFlame', 'LambdaVoid', 'MuCrystal',
      'NuShadow', 'XiLight', 'OmicronDark', 'PiCircle', 'RhoSpiral', 'SigmaCore',
      'TauEnergy', 'UpsilonBeam', 'PhiGold', 'ChiSilver', 'PsiBronze', 'OmegaEnd',
      
      // Page 5 - Gaming Legends
      'Notch', 'Herobrine', 'Steve', 'Alex', 'Enderman', 'Creeper',
      'Zombie', 'Skeleton', 'Spider', 'Witch', 'Villager', 'Piglin',
      'Blaze', 'Ghast', 'Wither', 'Dragon', 'Guardian', 'Shulker',
      'Phantom', 'Ravager', 'Pillager', 'Vindicator', 'Evoker', 'Vex',
      'Strider', 'Hoglin', 'Zoglin', 'Pigman', 'Magma', 'Slime',
      'Silverfish', 'Endermite', 'Bat', 'Squid', 'Dolphin', 'Turtle',
      'Panda', 'Polar', 'Wolf', 'Cat', 'Ocelot', 'Parrot',
      
      // Page 6 - Mythical Creatures
      'Phoenix', 'Griffin', 'Unicorn', 'Pegasus', 'Kraken', 'Leviathan',
      'Titan', 'Golem', 'Minotaur', 'Centaur', 'Sphinx', 'Chimera',
      'Hydra', 'Cerberus', 'Banshee', 'Valkyrie', 'Seraph', 'Cherub',
      'Demon', 'Angel', 'Fairy', 'Elf', 'Dwarf', 'Orc',
      'Troll', 'Goblin', 'Hobbit', 'Giant', 'Cyclops', 'Medusa',
      'Siren', 'Nymph', 'Dryad', 'Naiad', 'Salamander', 'Sylph',
      'Gnome', 'Pixie', 'Sprite', 'Wraith', 'Lich', 'Vampire',
      
      // Page 7 - Elements & Forces
      'Fire', 'Water', 'Earth', 'Air', 'Lightning', 'Ice',
      'Shadow', 'Light', 'Void', 'Chaos', 'Order', 'Time',
      'Space', 'Gravity', 'Energy', 'Matter', 'Spirit', 'Soul',
      'Mind', 'Body', 'Heart', 'Will', 'Power', 'Strength',
      'Speed', 'Agility', 'Wisdom', 'Intelligence', 'Courage', 'Honor',
      'Justice', 'Peace', 'War', 'Love', 'Hate', 'Hope',
      'Fear', 'Joy', 'Sorrow', 'Anger', 'Calm', 'Storm',
      
      // Page 8 - Colors & Gems
      'Ruby', 'Sapphire', 'Emerald', 'Diamond', 'Topaz', 'Amethyst',
      'Opal', 'Pearl', 'Jade', 'Onyx', 'Quartz', 'Garnet',
      'Crimson', 'Scarlet', 'Azure', 'Cobalt', 'Violet', 'Indigo',
      'Golden', 'Silver', 'Bronze', 'Copper', 'Platinum', 'Titanium',
      'Obsidian', 'Marble', 'Granite', 'Crystal', 'Prism', 'Spectrum',
      'Rainbow', 'Aurora', 'Nebula', 'Galaxy', 'Comet', 'Meteor',
      'Star', 'Moon', 'Sun', 'Eclipse', 'Dawn', 'Dusk',
      
      // Page 9 - Nature & Weather
      'Thunder', 'Lightning', 'Rain', 'Snow', 'Hail', 'Mist',
      'Fog', 'Cloud', 'Wind', 'Breeze', 'Gale', 'Hurricane',
      'Tornado', 'Cyclone', 'Blizzard', 'Avalanche', 'Earthquake', 'Volcano',
      'Ocean', 'River', 'Lake', 'Stream', 'Waterfall', 'Glacier',
      'Desert', 'Forest', 'Jungle', 'Mountain', 'Valley', 'Canyon',
      'Cave', 'Cavern', 'Cliff', 'Peak', 'Summit', 'Ridge',
      'Meadow', 'Prairie', 'Tundra', 'Savanna', 'Marsh', 'Swamp'
    ];

    const skinNames = [
      'Dragon Warrior', 'Crystal Mage', 'Shadow Assassin', 'Fire Elemental', 'Ice Queen',
      'Lightning Mage', 'Earth Guardian', 'Wind Walker', 'Ocean Master', 'Star Guardian',
      'Moon Priestess', 'Sun Knight', 'Dark Paladin', 'Light Cleric', 'Nature Druid',
      'Cyber Ninja', 'Space Explorer', 'Neon Samurai', 'Tech Warrior', 'Digital Ghost',
      'Quantum Soldier', 'Plasma Hunter', 'Void Walker', 'Circuit Breaker', 'Data Miner',
      'Hologram', 'Synthwave', 'Cyberpunk', 'Android', 'Cyborg',
      'Arctic Explorer', 'Desert Nomad', 'Forest Ranger', 'Mountain Climber', 'Cave Dweller',
      'Treasure Hunter', 'Jungle Explorer', 'Ocean Diver', 'Sky Pilot', 'Underground Miner',
      'Volcano Researcher', 'Storm Chaser', 'Time Traveler', 'Dimension Hopper', 'Portal Walker',
      'Steampunk Engineer', 'Mad Scientist', 'Royal Guard', 'Merchant', 'Blacksmith',
      'Alchemist', 'Librarian', 'Chef', 'Artist', 'Musician',
      'Architect', 'Inventor', 'Detective', 'Spy', 'Agent',
      'Phoenix Rider', 'Dragon Tamer', 'Unicorn Guardian', 'Griffin Master', 'Pegasus Knight',
      'Kraken Hunter', 'Leviathan Slayer', 'Titan Warrior', 'God Slayer', 'Demon Hunter',
      'Angel Warrior', 'Celestial Being', 'Cosmic Entity', 'Void Lord', 'Chaos Master'
    ];

    const authors = [
      'SkinMaster', 'TechCrafter', 'HistoryFan', 'CosmicBuilder', 'NatureLover',
      'SeaAdventurer', 'GearHead', 'IceWalker', 'SandDrifter', 'NeonBlade',
      'MysticCrafter', 'DarkBlade', 'FireForge', 'FrostBite', 'StormCaller',
      'RockSolid', 'WindDancer', 'WaveRider', 'StarGazer', 'MoonWalker',
      'SunShine', 'ShadowMaster', 'LightBringer', 'VoidCrawler', 'TimeBender'
    ];

    // Generate ALL skins for all pages (30 skins total for 10 pages)
    const totalSkins = 30;
    
    return Array.from({ length: totalSkins }, (_, i) => {
      const username = allUsernames[i] || `Player${i + 1}`;
      const skinNameIndex = i % skinNames.length;
      const authorIndex = i % authors.length;
      
      return {
        id: `skin-${i}-${username}`,
        name: skinNames[skinNameIndex],
        author: authors[authorIndex],
        downloads: Math.floor(Math.random() * 20000) + 1000 + (i * 50),
        likes: Math.floor(Math.random() * 1500) + 100 + (i * 10),
        imageUrl: `https://mc-heads.net/avatar/${username}/64`,
        renderUrl: `https://mc-heads.net/body/${username}/200`,
        downloadUrl: `https://mc-heads.net/skin/${username}`,
        tags: ['custom', 'gallery', skinNames[skinNameIndex].toLowerCase().replace(' ', '-')],
        model: (i % 3 === 0) ? 'alex' : 'steve',
        uuid: `${username}-${i}-unique`
      };
    });
  };

  useEffect(() => {
    fetchSkinsFromNameMC(currentPage);
  }, [currentPage]);

  useEffect(() => {
    const fallbackSelected = selectedSkin ? extractSkinUsername(selectedSkin) : '';
    const targetUsername = (selectedSkinUsername || fallbackSelected || '').trim();

    if (!targetUsername) {
      setSelectedSkinId(null);
      return;
    }

    const match = skins.find(
      (skin) => extractSkinUsername(skin).toLowerCase() === targetUsername.toLowerCase()
    );

    if (match) {
      setSelectedSkinId(match.id);
      return;
    }

    setSelectedSkinId(null);
  }, [skins, selectedSkinUsername, selectedSkin]);

  const filteredSkins = skins;

  if (loading) {
    return (
      <div className="w-full h-96 flex items-center justify-center">
        <div className="text-white text-lg">Loading skins...</div>
      </div>
    );
  }

  // Show only 3 skins per page to match cape layout exactly
  const skinsPerPage = 3;
  const startIndex = currentPage * skinsPerPage;
  const pageSkins = filteredSkins.slice(startIndex, startIndex + skinsPerPage);

  const ITEMS_PER_PAGE = 3;

  return (
    <>
      <div className="relative grid grid-cols-1 border-x border-white/10 md:grid-cols-3 max-w-6xl mx-auto w-full">
        <div className="-translate-x-1/2 -top-px pointer-events-none absolute left-1/2 w-screen border-t border-white/10" />

        {pageSkins.map((skin, index) => {
          const isSelected = selectedSkinId === skin.id;
          const borderClasses = `
            ${index < 2 ? 'border-b md:border-b-0 md:border-r' : ''} 
            border-white/10
          `;

          return (
            <div
              key={skin.id}
              onClick={async () => {
                setSelectedSkinId(skin.id);
                onSkinSelect(skin);
                if ((window as any).handleApplySkin) {
                  await (window as any).handleApplySkin(skin);
                }
              }}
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
                  <span>{skin.name}</span>
                </div>
                <div
                  className="text-[11px] font-extralight tracking-widest text-center text-white"
                  style={{ fontFamily: "'ClashDisplay', sans-serif", fontWeight: 200 }}
                >
                  By {skin.author}
                </div>
              </div>

              {/* Center Showcase Area */}
              <div className="relative z-10 flex-1 flex items-end justify-center pt-8 mt-2 overflow-hidden">
                <div className="flex items-end justify-center transition-transform duration-300 group-hover:scale-[1.12] scale-[1.1] origin-bottom translate-y-[2px]">
                  <img
                    src={skin.renderUrl}
                    alt={skin.name}
                    className="w-auto h-auto max-h-[290px] object-contain object-bottom"
                    style={{ imageRendering: 'pixelated' }}
                    onError={(e) => {
                      (e.target as HTMLImageElement).src = skin.imageUrl;
                    }}
                  />
                </div>
              </div>

              {/* Active Accent if selected (Light Blue Glow) */}
              {isSelected && (
                <>
                  <div className="absolute inset-0 pointer-events-none z-0 overflow-hidden">
                    <div className="absolute -bottom-[50%] -left-[20%] right-[20%] w-[140%] h-[80%] blur-[70px]" style={{ backgroundImage: `radial-gradient(ellipse at center, #a855f788 0%, transparent 70%)` }} />
                    <div className="absolute -bottom-[40%] -left-[10%] right-[10%] w-[120%] h-[60%] blur-[60px]" style={{ backgroundImage: `radial-gradient(ellipse at center, #a855f7aa 0%, transparent 70%)` }} />
                    <div className="absolute -bottom-[20%] left-[0%] right-[20%] w-[100%] h-[50%] blur-[47px]" style={{ backgroundImage: `radial-gradient(ellipse at center, #a855f7cc 0%, transparent 70%)` }} />
                    <div className="absolute -bottom-[10%] left-[10%] right-[10%] w-[80%] h-[30%] opacity-30 blur-[30px] mix-blend-screen" style={{ backgroundImage: `radial-gradient(ellipse at center, #ffffff 0%, transparent 70%)` }} />
                  </div>
                  <div className="absolute inset-0 border-[2px] border-white shadow-[0_0_12px_rgba(255,255,255,0.7),inset_0_0_12px_rgba(255,255,255,0.3)] z-10 pointer-events-none" />
                </>
              )}
            </div>
          );
        })}

        {/* Empty placeholders if less than ITEMS_PER_PAGE items */}
        {Array.from({ length: Math.max(0, ITEMS_PER_PAGE - pageSkins.length) }).map(
          (_, idx) => {
            const index = pageSkins.length + idx;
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
          }
        )}
        <div className="-translate-x-1/2 -bottom-px pointer-events-none absolute left-1/2 w-screen border-b border-white/10" />
      </div>
      
      {/* Dash Pagination */}
      {totalPages > 1 && setCurrentPage && (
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
    </>
  );
};
