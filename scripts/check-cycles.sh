#!/usr/bin/env bash
# 全仓**包级环**断言 —— 任意两个包不得互相 import。
#
# 为什么需要：Maven 只保证模块级无环，包级环编译器完全不管。2026-11-10 体检时
# 全仓有 19 对互引（data 8 对、analyst 7 对、harness/app 各 1 对 + 3 对同层），
# 全部清掉后又因为几次搬包短暂复现过 —— 靠"下次注意"是留不住的。
#
# 口径（重要）：
#   1. **只认 import**，不认文本匹配。上一轮我用"类名是否出现在文件里"判环，
#      把 `{@link X}` 与错误文案都算了进去，误判出"18 个类的强连通块"；
#   2. **不计父子关系**（`a` 与 `a.b`）：根包与自己的子包互引是层级结构的正常形态，
#      计进去等于要求每个有子包的项目都判红；
#   3. 通配 import `com.x.Y.*` 归到包 `com.x.Y`。
#
# 用法：bash scripts/check-cycles.sh      （绑在 mvn verify；命中即非零退出）

set -u
fail=0

hits=$(perl -e '
use strict; use warnings;
my %out;                     # pkg -> {dep -> 1}
for my $f (map { chomp; $_ } `find . -path "*/src/main/*" -name "*.java" -not -path "*/target/*"`) {
    open my $fh, "<", $f or next;
    my ($pkg, @deps);
    while (my $l = <$fh>) {
        $pkg = $1 if $l =~ /^package\s+([\w.]+);/;
        if ($l =~ /^import\s+(com\.jujin\.agent\.[\w.]+);/) {
            my $i = $1;
            $i =~ s/\.\*$//;
            $i =~ s/\.[A-Z]\w*$//;      # 去掉类名（末段大写开头）
            push @deps, $i;
        }
    }
    close $fh;
    next unless $pkg;
    $out{$pkg}{$_} = 1 for @deps;
}
my %seen;
for my $a (sort keys %out) {
    for my $b (sort keys %{ $out{$a} }) {
        next if $a eq $b || $a =~ /^\Q$b\E\./ || $b =~ /^\Q$a\E\./;   # 父子不计
        next unless $out{$b} && $out{$b}{$a};
        my ($x, $y) = sort ($a, $b);
        next if $seen{"$x|$y"}++;
        print "$x  <->  $y\n";
    }
}
' 2>/dev/null)

if [ -n "$hits" ]; then
    echo "❌ 包级互引（两个包互相 import，层级不清）："
    echo "$hits" | sed 's/^/   /'
    echo "   修法：把其中一侧依赖的那个类下沉到更低的包（参照 core / support / storage 的做法），"
    echo "   不要为了消环把逻辑搬来搬去。"
    fail=1
fi

if [ "$fail" -eq 0 ]; then
    echo "✅ 全仓包级无互引（父子关系不计）"
fi
exit "$fail"
