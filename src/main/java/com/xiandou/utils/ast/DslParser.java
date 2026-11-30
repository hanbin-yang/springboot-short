package com.xiandou.utils.ast;

import com.xiandou.utils.ast.DslAst.AndNode;
import com.xiandou.utils.ast.DslAst.Node;
import com.xiandou.utils.ast.DslAst.NotNode;
import com.xiandou.utils.ast.DslAst.OrNode;
import com.xiandou.utils.ast.DslAst.TermNode;
import com.xiandou.utils.ast.DslLexer.Token;
import com.xiandou.utils.ast.DslLexer.TokenType;

import java.util.ArrayList;
import java.util.List;

/**
 * DSL 语法分析器：递归下降解析 Token 流，构造 AST。
 *
 * <p>优先级：OR → AND → NOT → primary，与 Lucene/ES query_string 一致。</p>
 */
final class DslParser {

    private final List<Token> tokens;
    private int idx;

    private DslParser(List<Token> tokens) {
        this.tokens = tokens;
    }

    /** 把一条 DSL 策略解析成 AST；语法错误时抛 IllegalArgumentException */
    static Node parse(String dslPattern) {
        return new DslParser(new DslLexer(dslPattern).tokenize()).parseTokens();
    }

    private Node parseTokens() {
        Node node = parseOr();
        if (peek().type != TokenType.EOF) {
            throw new IllegalArgumentException("策略中存在多余内容: " + peek().type);
        }
        return node;
    }

    private Node parseOr() {
        List<Node> nodes = new ArrayList<>();
        nodes.add(parseAnd());
        while (peek().type == TokenType.OR) {
            idx++;
            nodes.add(parseAnd());
        }
        return nodes.size() == 1 ? nodes.get(0) : new OrNode(nodes);
    }

    private Node parseAnd() {
        List<Node> nodes = new ArrayList<>();
        nodes.add(parseNot());
        while (true) {
            TokenType type = peek().type;
            if (type == TokenType.AND) {
                idx++;
            } else if (type == TokenType.NOT) {
                // ES 允许否定子句省略 AND：message:"a" -message:"b" / message:"a" NOT message:"b"
                // 这里不消耗 NOT，交给 parseNot 处理，避免把 NOT 当成普通运算符
            } else {
                break;
            }
            nodes.add(parseNot());
        }
        return nodes.size() == 1 ? nodes.get(0) : new AndNode(nodes);
    }

    private Node parseNot() {
        if (peek().type == TokenType.NOT) {
            idx++;
            return new NotNode(parseNot());
        }
        return parsePrimary();
    }

    private Node parsePrimary() {
        Token token = peek();
        if (token.type == TokenType.LPAREN) {
            idx++;
            Node node = parseOr();
            if (peek().type == TokenType.RPAREN) {
                idx++;
            }
            return node;
        }
        if (token.type == TokenType.TERM) {
            idx++;
            return new TermNode(token.field, token.value);
        }
        throw new IllegalArgumentException("策略语法错误， unexpected token: " + token.type);
    }

    private Token peek() {
        return idx < tokens.size() ? tokens.get(idx) : DslLexer.EOF_TOKEN;
    }
}
