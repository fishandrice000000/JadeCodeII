"""备份工具的命令入口。"""

import argparse


def main():
    parser = argparse.ArgumentParser(prog="backup-lab")
    parser.add_argument("command")
    parser.add_argument("request")
    parser.parse_args()
    parser.error("备份命令待实现")


if __name__ == "__main__":
    main()
