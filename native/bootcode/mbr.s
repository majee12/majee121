# MBR boot code: loads the boot sector of the active partition. Runs at 0x7C00, moves itself to 0x0600.
.code16
.intel_syntax noprefix
.global _start
_start:
    cli
    xor ax, ax
    mov ss, ax
    mov sp, 0x7C00
    mov ds, ax
    mov es, ax
    sti
    cld
    mov si, 0x7C00
    mov di, 0x0600
    mov cx, 256
    rep movsw
    jmp 0x0000:OFFSET moved
moved:
    mov si, 0x07BE              # partition table of the moved copy
    mov cx, 4
find:
    cmp byte ptr [si], 0x80
    je found
    add si, 16
    loop find
    jmp fail
found:
    mov bp, si
    .byte 0x66, 0x6A, 0x00      # push dword 0      (LBA high)
    push dword ptr [si+8]       # LBA low
    .byte 0x6A, 0x00            # push 0            (segment)
    push 0x7C00                 # offset
    push 1                      # sectors
    push 0x10                   # packet size
    mov si, sp
    mov ah, 0x42
    int 0x13
    jc fail
    add sp, 16
    cmp word ptr [0x7DFE], 0xAA55
    jne fail
    mov si, bp
    jmp 0x0000:0x7C00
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
message:
    .asciz "Boot error"
