"""维护工具的命令入口。"""

import argparse


def main():
    parser = argparse.ArgumentParser(prog="config-tool")
    parser.add_argument("command")
    parser.parse_args()
    parser.error("配置命令待实现")


if __name__ == "__main__":
    main()
