# FAT32 boot sector code (offset 90 of the sector): loads \BOOTMGR to 2000:0000 and runs it.
# Reads the BPB at 0x7C00, so BPB_HiddSec must be the partition's start sector. Needs INT 13h extensions.
.code16
.intel_syntax noprefix
.global _start
_start:
    cli
    xor ax, ax
    mov ds, ax
    mov es, ax
    mov ss, ax
    mov sp, 0x7C00
    sti
    cld
    mov byte ptr [0x7C40], dl
    movzx eax, byte ptr [0x7C10]        # number of FATs
    mul dword ptr [0x7C24]              # sectors per FAT
    movzx ecx, word ptr [0x7C0E]        # reserved sectors
    add eax, ecx
    add eax, dword ptr [0x7C1C]         # hidden sectors
    mov ebp, eax                        # first data sector
    mov eax, dword ptr [0x7C2C]         # root directory cluster
dir_cluster:
    push eax
    call cluster_lba
dir_sector:
    mov bx, 0x8000
    call read
    mov di, 0x8000
entry:
    cmp byte ptr [di], 0
    je fail
    push di
    push cx
    mov si, OFFSET name
    mov cx, 11
    repe cmpsb
    pop cx
    pop di
    jne next_entry
    test byte ptr [di+11], 0x18         # not a label or directory
    jz found
next_entry:
    add di, 32
    cmp di, 0x8200
    jb entry
    inc eax
    loop dir_sector
    pop eax
    call next_cluster
    jb dir_cluster
    jmp fail
found:
    push word ptr [di+20]
    push word ptr [di+26]
    pop eax                             # first cluster of the file
    mov bx, 0x2000
    mov es, bx
load_cluster:
    push eax
    call cluster_lba
load_sector:
    xor bx, bx
    call read
    mov dx, es
    add dx, 0x20
    mov es, dx
    inc eax
    loop load_sector
    pop eax
    call next_cluster
    jb load_cluster
    mov dl, byte ptr [0x7C40]
    jmp 0x2000:0x0000

cluster_lba:                            # eax = cluster -> eax = sector, cx = sectors per cluster
    movzx ecx, byte ptr [0x7C0D]
    sub eax, 2
    mul ecx
    add eax, ebp
    ret

next_cluster:                           # eax = cluster -> eax = next one; carry set while the chain goes on
    mov di, ax
    shl di, 2
    and di, 0x1FF
    shr eax, 7
    movzx ecx, word ptr [0x7C0E]
    add eax, ecx
    add eax, dword ptr [0x7C1C]
    push es
    xor bx, bx
    mov es, bx
    mov bx, 0x8200
    call read
    pop es
    mov eax, dword ptr [di+0x8200]
    and eax, 0x0FFFFFFF
    cmp eax, 0x0FFFFFF8
    ret

read:                                   # sector eax -> es:bx
    pushad
    .byte 0x66, 0x6A, 0x00              # push dword 0
    push eax
    push es
    push bx
    push 1
    push 0x10
    mov si, sp
    mov ah, 0x42
    mov dl, byte ptr [0x7C40]
    int 0x13
    jc fail
    add sp, 16
    popad
    ret

fail:
    mov si, OFFSET message
print:
    lodsb
    test al, al
    jz halt
    mov ah, 0x0E
    mov bx, 7
    int 0x10
    jmp print
halt:
    hlt
    jmp halt
name:
    .ascii "BOOTMGR    "
message:
    .asciz "BOOTMGR error"
