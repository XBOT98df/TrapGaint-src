import sys

with open('client/src/pages/Launcher.tsx', 'r') as f:
    lines = f.readlines()

new_lines = []
skip = False
count = 0

for i, line in enumerate(lines):
    if '{activeTab === "servers" && (' in line and 'className="flex-1 relative overflow-hidden"' in lines[i+2] if i+2 < len(lines) else False:
        if '<div' in lines[i+1]:
            # Found the start of the block
            skip = True
            indent = line[:line.find('{')]
            new_lines.append(line)
            new_lines.append(indent + '  <div className="flex-1 relative overflow-hidden">\n')
            new_lines.append(indent + '    <CursorGallery \n')
            new_lines.append(indent + '      equippedCursor={equippedCursor} \n')
            new_lines.append(indent + '      setEquippedCursor={setEquippedCursor} \n')
            new_lines.append(indent + '      activeWKey={activeWKey} \n')
            new_lines.append(indent + '      activeSKey={activeSKey} \n')
            new_lines.append(indent + '    />\n')
            new_lines.append(indent + '  </div>\n')
            new_lines.append(indent + ')}\n')
            count += 1
            continue
            
    if skip:
        # Check if we've reached the end of the block.
        # The block ends right before '{activeTab === "news" && renderNews()}'
        if '{activeTab === "news" && renderNews()}' in line:
            skip = False
            new_lines.append(line)
        continue

    # Add import statement if not already added
    if 'import { AccountDialog }' in line:
        new_lines.append(line)
        new_lines.append('import { CursorGallery } from "@/components/CursorGallery";\n')
        continue

    new_lines.append(line)

with open('client/src/pages/Launcher.tsx', 'w') as f:
    f.writelines(new_lines)

print(f"Replaced {count} blocks")
