import sys

with open('client/src/pages/Launcher.tsx', 'r') as f:
    lines = f.readlines()

new_lines = []
skip = False
count = 0

for i, line in enumerate(lines):
    if "{skinsActiveTab === 'capes' && (" in line and "div className=\"h-full flex items-center justify-center p-8\"" in lines[i+1] if i+1 < len(lines) else False:
        if '<div' in lines[i+1]:
            # Found the start of the block
            skip = True
            indent = line[:line.find('{')]
            new_lines.append(line)
            # The replacement block
            new_lines.append(indent + '  <CapeGallery\n')
            new_lines.append(indent + '    capes={DISPLAY_CAPE_OPTIONS}\n')
            new_lines.append(indent + '    selectedCapeIndex={normalizedSelectedCapeIndex}\n')
            new_lines.append(indent + '    onSelectCape={async (index) => {\n')
            new_lines.append(indent + '      setSelectedCapeIndex(index);\n')
            new_lines.append(indent + '      try {\n')
            new_lines.append(indent + '        const { invoke } = await import("@tauri-apps/api/core");\n')
            new_lines.append(indent + '        await invoke("set_selected_cape", { capeIndex: index });\n')
            new_lines.append(indent + '        dynamicIsland.addState({\n')
            new_lines.append(indent + '          type: "notification",\n')
            new_lines.append(indent + '          title: `Cape applied!`,\n')
            new_lines.append(indent + '          subtitle: "Restart game to see changes",\n')
            new_lines.append(indent + '          icon: <Check className="w-4 h-4" />,\n')
            new_lines.append(indent + '          color: "success",\n')
            new_lines.append(indent + '          duration: 5000,\n')
            new_lines.append(indent + '        });\n')
            new_lines.append(indent + '      } catch (error) {\n')
            new_lines.append(indent + '        console.error("Failed to apply cape:", error);\n')
            new_lines.append(indent + '        dynamicIsland.addState({\n')
            new_lines.append(indent + '          type: "notification",\n')
            new_lines.append(indent + '          title: "Cape not applied",\n')
            new_lines.append(indent + '          subtitle: String(error),\n')
            new_lines.append(indent + '          icon: <X className="w-4 h-4" />,\n')
            new_lines.append(indent + '          color: "error",\n')
            new_lines.append(indent + '          duration: 5000,\n')
            new_lines.append(indent + '        });\n')
            new_lines.append(indent + '      }\n')
            new_lines.append(indent + '    }}\n')
            new_lines.append(indent + '    activeWKey={activeWKey}\n')
            new_lines.append(indent + '    activeSKey={activeSKey}\n')
            new_lines.append(indent + '    currentPage={currentPage}\n')
            new_lines.append(indent + '    setCurrentPage={setCurrentPage}\n')
            new_lines.append(indent + '    totalPages={CAPE_TOTAL_PAGES}\n')
            new_lines.append(indent + '  />\n')
            new_lines.append(indent + ')}\n')
            count += 1
            continue
            
    if skip:
        # End of the block is marked by `{skinsActiveTab === 'custom-skins' && (`
        if "{skinsActiveTab === 'custom-skins' && (" in line:
            skip = False
            new_lines.append(line)
        continue

    # Add import statement if not already added
    if 'import { CursorGallery } from "@/components/CursorGallery";' in line:
        new_lines.append(line)
        new_lines.append('import { CapeGallery } from "@/components/CapeGallery";\n')
        continue

    new_lines.append(line)

with open('client/src/pages/Launcher.tsx', 'w') as f:
    f.writelines(new_lines)

print(f"Replaced {count} capes blocks")
