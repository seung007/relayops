from pathlib import Path

from reportlab.lib import colors
from reportlab.lib.enums import TA_CENTER, TA_LEFT
from reportlab.lib.pagesizes import A4
from reportlab.lib.styles import ParagraphStyle, getSampleStyleSheet
from reportlab.lib.units import mm
from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.ttfonts import TTFont
from reportlab.platypus import (
    BaseDocTemplate,
    Frame,
    KeepTogether,
    PageBreak,
    PageTemplate,
    Paragraph,
    Spacer,
    Table,
    TableStyle,
)
from pypdf import PdfReader, PdfWriter


ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / "output" / "pdf" / "RelayOps_MVP1_설계.pdf"

INK = colors.HexColor("#17201D")
GREEN = colors.HexColor("#275F49")
GREEN_SOFT = colors.HexColor("#E9F2ED")
LIME = colors.HexColor("#D8F264")
MUTED = colors.HexColor("#66736D")
LINE = colors.HexColor("#DDE5E0")
SOFT = colors.HexColor("#F5F7F6")
AMBER = colors.HexColor("#9A6514")
AMBER_SOFT = colors.HexColor("#FFF4D8")
RED = colors.HexColor("#AA3E35")


def register_fonts():
    pdfmetrics.registerFont(TTFont("Malgun", r"C:\Windows\Fonts\malgun.ttf"))
    pdfmetrics.registerFont(TTFont("MalgunBold", r"C:\Windows\Fonts\malgunbd.ttf"))


def styles():
    base = getSampleStyleSheet()
    return {
        "title": ParagraphStyle(
            "title", parent=base["Title"], fontName="MalgunBold", fontSize=24,
            leading=31, textColor=INK, alignment=TA_LEFT, spaceAfter=5 * mm,
        ),
        "kicker": ParagraphStyle(
            "kicker", parent=base["Normal"], fontName="MalgunBold", fontSize=8.5,
            leading=11, textColor=GREEN, spaceAfter=2 * mm,
        ),
        "subtitle": ParagraphStyle(
            "subtitle", parent=base["Normal"], fontName="Malgun", fontSize=11.5,
            leading=18, textColor=MUTED, spaceAfter=5 * mm,
        ),
        "h1": ParagraphStyle(
            "h1", parent=base["Heading1"], fontName="MalgunBold", fontSize=16,
            leading=22, textColor=INK, spaceBefore=2 * mm, spaceAfter=3.5 * mm,
        ),
        "h2": ParagraphStyle(
            "h2", parent=base["Heading2"], fontName="MalgunBold", fontSize=11.5,
            leading=16, textColor=GREEN, spaceBefore=2.5 * mm, spaceAfter=2 * mm,
        ),
        "body": ParagraphStyle(
            "body", parent=base["BodyText"], fontName="Malgun", fontSize=9.4,
            leading=15, textColor=INK, spaceAfter=2.2 * mm, wordWrap="CJK",
        ),
        "small": ParagraphStyle(
            "small", parent=base["BodyText"], fontName="Malgun", fontSize=8.2,
            leading=12.5, textColor=MUTED, wordWrap="CJK",
        ),
        "table": ParagraphStyle(
            "table", parent=base["BodyText"], fontName="Malgun", fontSize=8.1,
            leading=11.7, textColor=INK, wordWrap="CJK",
        ),
        "table_bold": ParagraphStyle(
            "table_bold", parent=base["BodyText"], fontName="MalgunBold", fontSize=8.2,
            leading=11.7, textColor=INK, wordWrap="CJK",
        ),
        "table_header": ParagraphStyle(
            "table_header", parent=base["BodyText"], fontName="MalgunBold", fontSize=8.2,
            leading=11.7, textColor=colors.white, wordWrap="CJK",
        ),
        "flow": ParagraphStyle(
            "flow", parent=base["BodyText"], fontName="MalgunBold", fontSize=9,
            leading=15, textColor=GREEN, alignment=TA_CENTER, wordWrap="CJK",
        ),
        "quote": ParagraphStyle(
            "quote", parent=base["BodyText"], fontName="MalgunBold", fontSize=11,
            leading=17, textColor=INK, alignment=TA_LEFT, wordWrap="CJK",
        ),
    }


def p(text, style):
    return Paragraph(text, style)


def bullet(text, st):
    return p(f"<font color='#275F49'>●</font> &nbsp;{text}", st)


def info_box(text, st, background=GREEN_SOFT, accent=GREEN):
    table = Table([[p(text, st)]], colWidths=[174 * mm])
    table.setStyle(TableStyle([
        ("BACKGROUND", (0, 0), (-1, -1), background),
        ("BOX", (0, 0), (-1, -1), 0.7, accent),
        ("LINEBEFORE", (0, 0), (0, -1), 4, accent),
        ("LEFTPADDING", (0, 0), (-1, -1), 12),
        ("RIGHTPADDING", (0, 0), (-1, -1), 12),
        ("TOPPADDING", (0, 0), (-1, -1), 10),
        ("BOTTOMPADDING", (0, 0), (-1, -1), 10),
    ]))
    return table


def make_table(rows, widths, st, header=True):
    converted = []
    for row_index, row in enumerate(rows):
        converted.append([
            p(str(cell), st["table_header"] if row_index == 0 and header else st["table"])
            for cell in row
        ])
    table = Table(converted, colWidths=widths, repeatRows=1 if header else 0, hAlign="LEFT")
    commands = [
        ("VALIGN", (0, 0), (-1, -1), "TOP"),
        ("GRID", (0, 0), (-1, -1), 0.45, LINE),
        ("LEFTPADDING", (0, 0), (-1, -1), 7),
        ("RIGHTPADDING", (0, 0), (-1, -1), 7),
        ("TOPPADDING", (0, 0), (-1, -1), 6),
        ("BOTTOMPADDING", (0, 0), (-1, -1), 6),
        ("BACKGROUND", (0, 1), (-1, -1), colors.white),
    ]
    if header:
        commands.extend([
            ("BACKGROUND", (0, 0), (-1, 0), INK),
            ("TEXTCOLOR", (0, 0), (-1, 0), colors.white),
            ("FONTNAME", (0, 0), (-1, 0), "MalgunBold"),
        ])
    for index in range(1 if header else 0, len(rows)):
        if index % 2 == 0:
            commands.append(("BACKGROUND", (0, index), (-1, index), SOFT))
    table.setStyle(TableStyle(commands))
    return table


def flow_box(items, st, color=GREEN_SOFT):
    cells = []
    widths = []
    for index, item in enumerate(items):
        cells.append(p(item, st["flow"]))
        widths.append((174 * mm - 4 * mm * (len(items) - 1)) / len(items))
        if index < len(items) - 1:
            cells.append(p("→", st["flow"]))
            widths.append(4 * mm)
    table = Table([cells], colWidths=widths)
    table.setStyle(TableStyle([
        ("BACKGROUND", (0, 0), (-1, -1), color),
        ("BOX", (0, 0), (-1, -1), 0.6, LINE),
        ("VALIGN", (0, 0), (-1, -1), "MIDDLE"),
        ("LEFTPADDING", (0, 0), (-1, -1), 4),
        ("RIGHTPADDING", (0, 0), (-1, -1), 4),
        ("TOPPADDING", (0, 0), (-1, -1), 9),
        ("BOTTOMPADDING", (0, 0), (-1, -1), 9),
    ]))
    return table


class RelayOpsDoc(BaseDocTemplate):
    def __init__(self, filename):
        super().__init__(
            filename, pagesize=A4, leftMargin=18 * mm, rightMargin=18 * mm,
            topMargin=18 * mm, bottomMargin=16 * mm, title="RelayOps MVP 1 설계",
            author="RelayOps",
        )
        frame = Frame(self.leftMargin, self.bottomMargin, self.width, self.height, id="main")
        self.addPageTemplates(PageTemplate(id="content", frames=[frame], onPage=self.decorate))

    def decorate(self, canvas, doc):
        canvas.saveState()
        canvas.setStrokeColor(LINE)
        canvas.setLineWidth(0.5)
        canvas.line(18 * mm, A4[1] - 12 * mm, A4[0] - 18 * mm, A4[1] - 12 * mm)
        canvas.setFont("MalgunBold", 7.5)
        canvas.setFillColor(GREEN)
        canvas.drawString(18 * mm, A4[1] - 9 * mm, "RELAYOPS · CUSTOMER SERVICE AX CRM")
        canvas.setFont("Malgun", 7.5)
        canvas.setFillColor(MUTED)
        canvas.drawRightString(A4[0] - 18 * mm, 9 * mm, f"{doc.page}")
        canvas.restoreState()


def remove_date_metadata(path):
    reader = PdfReader(str(path))
    writer = PdfWriter()
    for page in reader.pages:
        writer.add_page(page)
    writer.add_metadata({"/Title": "RelayOps MVP 1 설계", "/Author": "RelayOps"})

    temporary = path.with_name(f"{path.stem}.tmp.pdf")
    with temporary.open("wb") as output:
        writer.write(output)
    temporary.replace(path)


def build():
    register_fonts()
    st = styles()
    overview = ParagraphStyle("overview", parent=st["body"], fontSize=10.5, leading=17)
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    story = []

    story += [
        p("RELAYOPS MVP 1", st["kicker"]),
        p("상담을 어떻게 해결할 것인가", st["title"]),
        p("RelayOps는 AI와 상담사가 함께 고객 문의를 해결하는 이커머스 고객 서비스 CRM이다. MVP 1에서는 배송·정책 안내와 출고 전 전체 주문 취소를 다룬다.", overview),
        Spacer(1, 3 * mm),
        p("고객이 같은 설명을 반복하지 않도록 한다", st["h2"]),
        p("담당자가 바뀌어도 상담이 이어져야 한다. 고객 정보와 주문, 이전 대화를 한 상담 건에 연결한다.", overview),
        p("AI는 긴 대화나 인계가 필요한 상담에서 <b>고객의 요청, 회사가 한 약속, 아직 해결하지 못한 일</b>을 요약한다. 상담사는 원문도 함께 확인할 수 있다.", overview),
        p("AI는 확인된 정보로 답하고, 불확실하면 사람에게 넘긴다", st["h2"]),
        p("배송 상태나 정책 질문은 근거와 안전 조건을 충족하면 AI가 고객에게 바로 답한다. 정책을 찾았다는 이유만으로 정답이라고 보지는 않는다.", overview),
        p("현재 적용되는 정책인지, 고객 질문과 주문 상황에 맞는지 확인한다. <b>근거가 부족하거나 고객이 사람을 요청하면 상담사에게 연결한다.</b>", overview),
        p("주문 취소는 권한이 있는 사람이 결정한다", st["h2"]),
        p("AI가 취소 요청을 이해했어도 혼자 주문을 취소하지 않는다. 시스템이 주문 상태와 정책을 확인한 뒤, <b>담당 상담사가 자신의 권한 안에서 실행 여부를 확인한다.</b>", overview),
        p("정책이 허용한 예외나 상담사 권한을 넘는 경우만 팀장이 판단한다. 정보가 부족하거나 지원하지 않는 처리는 팀장 승인으로도 실행하지 않는다.", overview),
        p("답변을 보냈는지가 아니라, 도움이 됐는지 확인한다", st["h2"]),
        p("고객이 답변을 이해하고 문제가 해결됐는지 확인한다. <b>미해결이면 상담사가 이어서 처리하며, 답이 없다는 이유만으로 해결됐다고 보지 않는다.</b>", overview),
        p("단순 배송 안내는 미리 정한 안내 문구와 AI 답변을 같은 주문 정보로 비교한다. 정확성, 이해하기 쉬운 정도, 응답 시간과 비용을 확인해 AI가 실제로 유용한지 평가한다.", overview),
        Spacer(1, 3 * mm),
        info_box("AI는 답할 수 있는 문의를 처리하고, 상담사는 사람의 판단이 필요한 일을 맡는다. <b>어느 쪽이 응대하든 고객의 문제 해결까지 상담을 이어간다.</b>", overview),
        Spacer(1, 3 * mm),
        p("이 문서는 MVP 1의 목표 설계와 검증 계획을 설명한다. 기능 구현이나 테스트 완료를 의미하지 않는다.", st["small"]),
        PageBreak(),
    ]

    story += [
        Spacer(1, 3 * mm),
        p("MVP 1 · CUSTOMER SERVICE AX CRM", st["kicker"]),
        p("RelayOps MVP 1 설계", st["title"]),
        p("AI는 안전한 문의를 처리하고, 상담사는 표준 상담 건을 해결하며, 팀장은 예외를 판단하고, 대표는 정책과 권한 체계를 결정하는 이커머스 고객 서비스 CRM", st["subtitle"]),
        p("<b>문서 버전:</b> 1.0 · <b>범위:</b> MVP 1 목표 설계(현재 구현 현황 제외)", st["small"]),
        Spacer(1, 3 * mm),
        info_box(
            "<b>한 문장 정의</b><br/>고객 문의를 상담 건(Case)으로 관리하고 고객·주문·이전 상담·정책·처리 결과를 연결하여, 문의가 실제로 해결될 때까지 책임자와 다음 행동을 관리한다.",
            st["quote"],
        ),
        Spacer(1, 7 * mm),
        p("1. 해결하려는 문제", st["h1"]),
        bullet("고객·주문·이전 상담·정책 정보가 여러 화면에 흩어져 있다.", st["body"]),
        bullet("담당자가 바뀌면 고객이 같은 내용을 다시 설명해야 한다.", st["body"]),
        bullet("현재 누구의 행동을 기다리는지 알기 어렵다.", st["body"]),
        bullet("모든 거래 업무를 팀장이 승인하면 예외 승인 업무가 쌓인다.", st["body"]),
        bullet("AI가 근거 없이 답하거나 거래 상태를 변경할 위험이 있다.", st["body"]),
        bullet("답변 이후 고객 문제가 실제로 해결됐는지 확인하지 못한다.", st["body"]),
        Spacer(1, 5 * mm),
        p("이번 MVP의 완성 범위", st["h2"]),
        make_table([
            ["문의 상황", "처리 방식", "확인할 결과"],
            ["배송·정책 안내", "근거와 안전 조건을 충족하면 AI 자동 답변", "고객이 답변을 이해하고 해결 여부를 선택할 수 있음"],
            ["출고 전 전체 주문 취소", "상담사 실행 확인, 허용된 예외는 팀장 승인 후 실행", "실제 취소 결과를 확인하고 고객에게 안내함"],
            ["사람 요청·불확실·실패", "자동 처리를 멈추고 맥락과 담당자를 연결", "담당자가 확인·처리를 이어가고 진행 상황과 결과를 안내함"],
        ], [49 * mm, 58 * mm, 67 * mm], st),
        PageBreak(),
    ]

    story += [
        p("2. 역할과 책임", st["h1"]),
        make_table([
            ["역할", "주요 책임", "하지 않는 일"],
            ["고객", "문의 등록, 추가 정보 제공, 해결 여부 확인", "내부 정책·감사 정보 확인"],
            ["AI", "문의·위험 신호 추출, 요약, 정책 설명, 답변·처리안 제안", "원본 DB 수정, 승인, 주문 처리 기능 직접 실행"],
            ["상담사", "배정된 상담 건 해결, 표준 거래 실행, 진행·결과 안내", "권한 밖 예외 승인"],
            ["팀장", "미배정·지연 상담함 관리, 정책상 예외·권한 초과 승인", "모든 상담과 표준 업무 직접 승인"],
            ["대표", "정책, 상담사 처리 한도, 응답 목표, 자동화 범위 결정", "개별 상담 건 처리·승인"],
        ], [25 * mm, 80 * mm, 69 * mm], st),
        Spacer(1, 6 * mm),
        p("책임 이동", st["h2"]),
        flow_box(["미배정<br/>팀장 책임", "상담사 배정", "고객 응답·진행<br/>상담사 책임"], st),
        Spacer(1, 4 * mm),
        info_box(
            "표준 거래의 실행 여부는 <b>담당 상담사</b>가 확인하고, 예외 거래는 <b>팀장</b>이 승인하거나 거절한다. 어느 경우에도 고객에게 진행 상황과 결과를 안내할 책임은 담당 상담사에게 남는다.",
            st["body"], AMBER_SOFT, AMBER,
        ),
        Spacer(1, 6 * mm),
        p("처리 권한의 핵심", st["h2"]),
        make_table([
            ["업무 성격", "처리 주체", "예시"],
            ["읽기 전용·저위험", "AI 자동 처리", "배송 상태, 송장, 일반 정책"],
            ["정책·권한 안의 표준 거래", "상담사 실행 확인", "MVP 1: 출고 전 전체 주문 취소"],
            ["허용된 예외·권한 초과", "팀장 예외 승인", "한도 초과, 특별 보상, 반복 예외, 책임 충돌"],
            ["정보·근거·기능 부족", "실행 금지 후 확인", "주문 확인 불가, 만료된 정책, 미지원 기능, 처리 결과 확인 불가"],
        ], [43 * mm, 48 * mm, 83 * mm], st),
        Spacer(1, 3 * mm),
        p("AI가 '저위험'을 제안해도 Java는 거래 사실·정책·권한을 확인한다. 거래 변경에는 필요한 사람 결정을 거친다. Java 규칙도 잘못 이해한 고객 문장을 모두 검출한다고 가정하지 않는다.", st["small"]),
        p("상담 요약은 긴 대화·담당 변경·이관·재문의에서 요청·약속·미해결 내용을 전달한다. 원문을 함께 확인할 수 있어야 한다. 짧은 문의는 간결하게 표현하며 매번 별도의 요약 호출을 요구하지 않는다.", st["small"]),
        PageBreak(),
    ]

    story += [
        p("3. 상담 처리 흐름", st["h1"]),
        p("저위험 문의", st["h2"]),
        flow_box(["고객 문의", "AI 맥락·정책 확인", "시스템 안전 검사", "자동 답변", "해결 확인"], st),
        Spacer(1, 5 * mm),
        p("표준 거래 업무", st["h2"]),
        flow_box(["취소 요청", "AI 처리안 제안", "표준 조건 검사", "상담사 실행 확인", "주문 취소·결과 안내"], st, AMBER_SOFT),
        Spacer(1, 5 * mm),
        p("예외 업무", st["h2"]),
        flow_box(["예외 발견", "예외 승인 요청", "팀장 승인·거절", "실행 또는 담당 부서 전달", "결과 안내"], st, colors.HexColor("#F1EDF7")),
        Spacer(1, 6 * mm),
        p("추가 질문과 실패", st["h2"]),
        make_table([
            ["상황", "처리"],
            ["고객이 제공할 정보가 부족함", "추가 질문 1회 후 고객 대기. 여전히 부족하면 사람에게 전달"],
            ["정책 없음·만료", "승인으로 우회하지 않고 자동 실행 차단"],
            ["AI 오류·낮은 확신도", "자동 답변과 실행을 중단하고 확인된 맥락을 사람에게 전달"],
            ["외부 주문 처리 시간 초과", "결과가 불명확하면 먼저 처리 결과를 조회한다. 재시도 가능한 오류만 같은 요청 식별자로 최초 포함 최대 3회 시도"],
            ["처리 결과를 확인할 수 없음", "완료로 표시하지 않고 실행 실패 상담함에서 확인"],
        ], [56 * mm, 118 * mm], st),
        Spacer(1, 5 * mm),
        info_box(
            "<b>중요:</b> 주문을 확인할 수 없거나 적용할 정책이 없는 요청은 팀장이 승인해도 안전해지지 않는다. 이 경우에는 승인을 기다리지 않고 필요한 정보를 다시 확인하거나 실행을 막는다.",
            st["body"], colors.HexColor("#FFF0EE"), RED,
        ),
        PageBreak(),
    ]

    story += [
        p("4. 거래 실행 기준", st["h1"]),
        p("상담사 실행 확인 조건", st["h2"]),
        p("아래 조건을 모두 충족할 때 상담사가 한 번의 확인으로 실행한다.", st["body"]),
        make_table([
            ["검사 항목", "조건"],
            ["식별", "고객과 주문이 정확히 연결됨"],
            ["거래 상태", "결제 완료·출고 전"],
            ["업무 범위", "MVP 1이 지원하는 출고 전 전체 주문 취소"],
            ["정책", "현재 승인·시행 중인 취소 정책 존재"],
            ["권한", "조직이 정한 상담사 처리 한도 이하"],
            ["안전", "중복 요청·상담사 처리 한도 초과·특별 예외·법적 분쟁 없음"],
        ], [48 * mm, 126 * mm], st),
        Spacer(1, 5 * mm),
        p("팀장 예외 승인 조건", st["h2"]),
        make_table([
            ["예외 유형", "예시"],
            ["상담사 처리 한도 초과", "상담사 허용 금액보다 큰 환불·보상"],
            ["허용된 정책 예외", "정책이 팀장 판단을 허용한 특별 보상·수동 조정"],
            ["반복·악용 위험", "동일 고객의 반복 보상 또는 예외 요청"],
            ["책임 충돌", "상담·물류·결제 부서의 처리 기준 불일치"],
            ["고객 권리 영향", "취소 거부·환불 제한처럼 고객 불이익이 큰 결정"],
        ], [48 * mm, 126 * mm], st),
        Spacer(1, 5 * mm),
        p("승인으로 해결할 수 없는 조건", st["h2"]),
        p("주문 확인 불가 · 정책 없음/만료 · MVP 1의 부분 취소처럼 지원하지 않는 기능 · 이미 출고된 주문의 취소 · 외부 처리 결과 확인 불가 · 중복 실행 여부 확인 불가", st["body"]),
        info_box(
            "거래 상태를 바꾸는 업무는 두 단계로 나눈다. 정책과 상담사 처리 한도 안의 표준 거래는 <b>담당 상담사가 실행을 확인</b>하고, 정책상 예외이거나 상담사의 권한을 넘는 거래만 <b>팀장이 승인</b>한다. 주문 확인·유효한 정책·지원 기능 확인 같은 안전 조건은 두 경우 모두 동일하게 적용한다. 팀장이 승인해도 MVP 1이 지원하지 않는 기능은 자동 실행하지 않고 담당 부서에 전달한다.",
            st["body"], GREEN_SOFT, GREEN,
        ),
        PageBreak(),
    ]

    story += [
        p("5. 상담 건 운영", st["h1"]),
        p("상태", st["h2"]),
        make_table([
            ["상태", "의미", "다음 행동"],
            ["진행중", "회사가 처리해야 함", "AI·상담사·팀장"],
            ["고객 대기", "추가 정보가 필요함", "고객"],
            ["해결됨", "필수 처리와 답변 후 해결 확인을 기다림", "고객"],
            ["종료됨", "해결 결과와 종료 사유가 확정됨", "없음"],
        ], [35 * mm, 88 * mm, 51 * mm], st),
        Spacer(1, 5 * mm),
        p("행동 기준 상담함", st["h2"]),
        make_table([
            ["상담함", "대상"],
            ["AI 처리 중", "AI가 분석하거나 답변 중"],
            ["사람 응답 필요", "상담사가 직접 대응해야 함"],
            ["실행 확인", "상담사가 표준 거래 실행을 확인해야 함"],
            ["예외 승인 대기", "팀장 판단이 필요함"],
            ["실행 실패", "재시도 또는 장애 확인이 필요함"],
            ["해결 확인", "고객의 해결 여부 확인을 기다림"],
        ], [48 * mm, 126 * mm], st),
        Spacer(1, 5 * mm),
        p("운영 기준", st["h2"]),
        p("아래 수치는 기능과 정책을 검증하기 위한 초기값이며, 실제 운영에서는 조직별 설정과 측정 결과에 따라 조정한다.", st["small"]),
        make_table([
            ["항목", "MVP 1 기준", "항목", "MVP 1 기준"],
            ["사람 연결 요청", "AI 자동 대응 중단·사람 상담 접수", "AI 자기평가 값", "0.7 미만이면 자동 발송 중단"],
            ["자동 답변", "상담 건당 1회", "외부 처리 시도", "최초 포함 최대 3회"],
            ["추가 질문·회복 응답", "합계 상담 건당 1회", "고객 정보 대기", "48시간"],
            ["반복 문의", "같은 의도·새 정보 없음 3회", "사람 응답 목표", "영업시간 기준 60분"],
            ["상담사 취소 한도", "100,000원 이하", "VIP", "사람 상담 배정 시 우선 고려"],
            ["운영시간", "평일 09:00~18:00", "확인·승인 유효기간", "24시간"],
        ], [35 * mm, 52 * mm, 35 * mm, 52 * mm], st),
        Spacer(1, 2 * mm),
        p("VIP는 조직이 정한 고객 등급이다. 데모에서는 최근 12개월 순결제 100만원 이상, 완료 주문 10건 이상, 관리자 사유 기록 지정 중 하나로 정한다. AI가 등급을 추정하지 않는다.", st["small"]),
        p("다음 사람 상담 배정에서는 긴급 사유·응답 기한·기존 약속을 VIP보다 우선한다. 진행 중 상담은 끊지 않고, 거래 확인·승인은 오래 기다린 순을 유지한다. AI 응답과 취소·보상 권한은 일반 고객과 같은 기준을 적용한다.", st["small"]),
        Spacer(1, 2 * mm),
        p("운영시간 밖에 사람이 필요하면 접수 사실·운영시간·다음 영업시간의 응답 목표를 안내하고, 근무 가능한 상담사가 생기면 배정한다.", st["small"]),
        Spacer(1, 2 * mm),
        p("부정 표현은 첫 발생만으로 이관하지 않는다. 짧은 공감 뒤 해결을 이어가며, 모욕·위협·회복 실패 또는 명확한 사람 요청은 기준에 따라 사람에게 전달한다. AI 자기평가 값은 정답 확률이 아니며 0.7 이상이어도 나머지 검사를 모두 통과해야 한다.", st["small"]),
        PageBreak(),
    ]

    story += [
        p("6. 기술 구조와 완료 기준", st["h1"]),
        p("기술 책임", st["h2"]),
        make_table([
            ["계층", "책임"],
            ["Next.js", "고객 화면, 상담 목록·대화·업무 3분할 콘솔"],
            ["Spring Boot", "상담 건·권한·상태·승인·주문 처리·감사 기록과 최종 안전 판정"],
            ["PostgreSQL", "고객·주문·상담·정책·승인·실행의 기준 데이터"],
            ["FastAPI", "문의 분류·요약·정책 검색·답변 생성"],
            ["LangChain", "Gemini 같은 AI 모델 연결과 일정한 응답 형식 관리"],
            ["LangGraph", "한 요청의 분류·검색·보정·생성·검사 관리. 분기 추적·실패 재현 효과는 별도 평가"],
            ["SQLite FTS", "정책을 검색해 AI 답변 생성에 제공하는 RAG의 검색 색인"],
        ], [42 * mm, 132 * mm], st),
        Spacer(1, 2 * mm),
        info_box(
            "정책 검색이 실패해도 정책 자체가 없다고 단정하지 않는다. 검색어 보정은 최대 1회이며, 이후에도 근거를 확보하지 못하면 이관한다. AI는 업무 DB를 직접 바꾸지 않는다. 내용 오류와 서비스 장애를 구분하고 발송 직전에 최신 맥락을 확인한다. 사람 승인·고객 대기는 Java와 DB가 관리한다. 답변 자동 재생성은 추가하지 않으며 오류 전달·동시성 계약은 검토 후 확정한다.",
            st["small"], GREEN_SOFT, GREEN,
        ),
        Spacer(1, 2 * mm),
        p("MVP 1 완료 기준", st["h2"]),
        make_table([
            ["#", "완료 조건"],
            ["1", "고객 문의가 상담 건으로 생성되고 주문·이전 상담과 연결된다."],
            ["2", "저위험 문의는 안전 조건을 통과해야 답변되며, 검출된 내용 오류가 있으면 발송하지 않는다."],
            ["3", "출고 전 전체 취소는 상담사가 확인하고 예외만 팀장에게 전달된다."],
            ["4", "확인·승인 전에는 거래 상태가 변경되지 않는다."],
            ["5", "같은 요청은 한 번만 실행되고 실패·재시도 결과가 남는다."],
            ["6", "고객이 답변을 이해하고 필요한 다음 행동을 할 수 있다. 미해결이면 같은 상담 건에서 사람 처리가 이어진다."],
            ["7", "담당·판정·확인·승인·실행·실패가 감사 이력에 남는다."],
            ["8", "상담사는 표준 업무, 팀장은 예외, 대표는 정책·권한 체계에 책임을 진다."],
        ], [12 * mm, 162 * mm], st),
        Spacer(1, 2 * mm),
        p("측정", st["h2"]),
        p("기존 해결 선택·재문의·만족도와 고객 역할 과업을 함께 본다. 미해결은 곧 AI 오답이 아니며 무응답도 확인된 해결이 아니다. AI 단독 처리와 사람이 이어받은 결과를 구분하고, 정확성·다음 행동 이해·고객 확인 해결을 따로 평가한다.", st["small"]),
        p("검증 순서: 고정 데이터 → 오류 전달 → 동시성 → 실제 AI·전체 화면 흐름 → 고객 역할 과업. 고객 역할 평가를 실제 고객 성과로 표현하지 않는다.", st["small"]),
        p("단순 배송 조회는 같은 주문 사실을 채운 고정 문안과 AI 답변을 비교한다. 정확성·질문 충족·고객 이해·지연·비용으로 효과를 확인하며, 템플릿 전용 제품 경로는 이 비교만으로 추가하지 않는다.", st["small"]),
        info_box(
            "문의 이해와 설명은 AI가 맡고, 실행은 시스템과 사람이 통제한다. <b>고객이 답변을 이해하고 실제 문제 해결로 이어지는지</b>를 함께 검증한다.",
            st["body"], AMBER_SOFT, AMBER,
        ),
    ]

    RelayOpsDoc(str(OUTPUT)).build(story)
    remove_date_metadata(OUTPUT)
    print(OUTPUT)


if __name__ == "__main__":
    build()
