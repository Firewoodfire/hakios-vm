/*
 * 极简 option ROM 桩（x86 实模式）。
 *
 * 为什么需要它：QEMU 的 virtio-pci 系列设备（virtio-tablet-pci / virtio-keyboard-pci /
 * virtio-net-pci …）在初始化时会把自己的一段固件（PCI 设备的 PXE/EFI option ROM）
 * 加载进 guest。这段固件不在 QEMU 二进制里，而是一个数据文件，叫 efi-virtio.rom，
 * 从 `-L` 指定的 data dir 读。找不到就报
 *     failed to find romfile "efi-virtio.rom"
 * 然后 virtio 设备初始化失败 —— 而 QEMU 是在 main() 里、在机器完全建立之前做的，
 * 于是**一串设备创建失败之后整体 exit(1)**，started=0，连串口都没打开。
 *
 * 而 virtio-tablet 是用来接触摸的：安卓上那块触摸屏的所有事件，
 * 全靠这个设备送进 guest。所以它不能删。
 *
 * 这个文件干的事：造一个"合法但空"的 option ROM。
 *   - 0x55 0xAA 签名（BIOS 扫描 ROM 时认这个）
 *   - size 字段 = 文件长度 / 512，向上取整
 *   - 一条 PnP 结构（PCIR），声明自己是 virtio 设备的 ROM
 *   - 入口是一条 ret（近返回），BIOS 调用它时立刻返回，什么都不做
 *
 * 真机上的 QEMU 加载它时会做一次合法性检查（pc_system_parse_flat_binary），
 * 头部格式对就接受，不会去跑里面的代码 —— 因为这不是 x86 机器，
 * 根本没有 BIOS 去执行这段实模式代码。所以我们只要"格式对"。
 */

#include <stdio.h>
#include <string.h>
#include <stdlib.h>

#define ROM_SIZE 1024        /* 两个 512 扇区 */
#define CODE_OFF 0x40        /* 入口偏移，落在 PnP 结构之后 */

int main(int argc, char **argv) {
    if (argc < 2) { fprintf(stderr, "usage: %s out.rom\n", argv[0]); return 1; }

    unsigned char rom[ROM_SIZE];
    memset(rom, 0, sizeof rom);

    /* ---- 1. 传统 option ROM 头 ---- */
    rom[0x00] = 0x55;
    rom[0x01] = 0xAA;
    rom[0x02] = ROM_SIZE / 512;   /* 以 512 字节为单位 */    /* size */

    /* 入口：近转移 jmp short +CODE_OFF（相对下一条指令） */
    rom[0x03] = 0xEB;
    rom[0x04] = CODE_OFF - 0x05;

    /* ---- 2. PnP 结构（PCIR），从 0x20 起 ---- */
    unsigned char *pnp = rom + 0x20;
    memcpy(pnp, "PCIR", 4);
    /* 厂商 ID：0x1AF4 = Red Hat / virtio */
    pnp[4] = 0xF4; pnp[5] = 0x1A;
    /* 设备 ID：0x1001 = QEMU 的 virtio 通用设备 ID（保留值） */
    pnp[6] = 0x01; pnp[7] = 0x10;
    /* 保留 */
    pnp[8] = 0x00; pnp[9] = 0x00;
    /* 结构长度 0x18，结构版本 0 */
    pnp[10] = 0x18; pnp[11] = 0x00;
    /* 结构类型 0x03 = PCI 数据 */
    pnp[12] = 0x03;
    /* 标识串下标 0（无） */
    pnp[13] = 0x00;
    /* PCIR 区长度 0x18 */
    pnp[14] = 0x18; pnp[15] = 0x00;
    /* 设备类型码 0x0000 */
    pnp[16] = 0x00; pnp[17] = 0x00;
    /* 设备标识 0x0000（bit7=0 表示"最后一项"） */
    pnp[18] = 0x00; pnp[19] = 0x00;

    /* ---- 3. 入口：ret（0xC3），立刻返回 ---- */
    rom[CODE_OFF] = 0xC3;

    FILE *f = fopen(argv[1], "wb");
    if (!f) { perror(argv[1]); return 1; }
    fwrite(rom, 1, sizeof rom, f);
    fclose(f);
    printf("wrote %s (%d bytes)\n", argv[1], ROM_SIZE);
    return 0;
}
