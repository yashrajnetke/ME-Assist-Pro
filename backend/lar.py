"""Generic XLSX LAR parser and safe report writer; no company data bundled."""
from io import BytesIO
from datetime import date, datetime
from zipfile import ZipFile, BadZipFile
from openpyxl import load_workbook, Workbook
from openpyxl.styles import Font, PatternFill
import hashlib
import re

MAX_BYTES=2_000_000
MAX_ROWS=10000
FIELDS=("serial","date","line","model","issue","solution","quantity")
HEADERS=("SR NO","Date","line no / Dept","model","LINE ISSUE","SOLUTION","NOS")
ALIASES={"sr no":"serial","srno":"serial","date":"date","line no / dept":"line","line no/ dept":"line","line no / department":"line","model":"model","line issue":"issue","solution":"solution","nos":"quantity"}

def cell_text(v):
    if v is None: return None
    if isinstance(v, (datetime,date)): return v.isoformat()
    return str(v).strip() or None

def parse_lar(data):
    if len(data)>MAX_BYTES: raise ValueError("Workbook exceeds 2 MB")
    try:
        with ZipFile(BytesIO(data)) as z:
            infos=z.infolist()
            if len(infos)>1000 or sum(i.file_size for i in infos)>20_000_000:
                raise ValueError("Workbook exceeds expanded size limit")
    except BadZipFile as e:
        raise ValueError("Invalid XLSX workbook") from e
    wb=load_workbook(BytesIO(data),read_only=True,data_only=True,keep_links=False)
    output=[]
    warnings=[]
    try:
        if len(wb.worksheets)>60: raise ValueError("Too many worksheets")
        for ws in wb.worksheets:
            mapping=None
            if (ws.max_column or 0)>100 or (ws.max_row or 0)>MAX_ROWS+100:
                raise ValueError("Worksheet exceeds size limits")
            for number,row in enumerate(ws.iter_rows(max_col=min(ws.max_column or 100,100),values_only=True),1):
                if number>MAX_ROWS+100: raise ValueError("Too many worksheet rows")
                if mapping is None:
                    if number>30: break
                    candidate={ALIASES[k]:i for i,v in enumerate(row) if (k:=re.sub(r"\s+"," ",str(v or "").strip().lower())) in ALIASES}
                    if "issue" in candidate and "solution" in candidate: mapping=candidate
                    continue
                record={f:cell_text(row[mapping[f]]) if f in mapping else None for f in FIELDS}
                if not record["issue"]: continue
                if any(v is not None and len(v)>8000 for v in record.values()):
                    raise ValueError("LAR cell exceeds 8000 characters")
                record.update(sheet=ws.title,row=number)
                output.append(record)
                if len(output)>MAX_ROWS: raise ValueError("Too many LAR records")
            if mapping is None: warnings.append(f"{ws.title}: no recognized LAR header")
            else:
                missing=[f for f in FIELDS if f not in mapping]
                if missing: warnings.append(f"{ws.title}: missing columns {', '.join(missing)}; stored as null")
    finally:
        wb.close()
    if not output: raise ValueError("No LAR issue rows recognized")
    return {"digest":hashlib.sha256(data).hexdigest(),"records":output,"warnings":warnings}

def export_lar(records):
    wb=Workbook()
    ws=wb.active
    ws.title="LAR"
    ws.append(HEADERS)
    for c in ws[1]:
        c.font=Font(bold=True,color="FFFFFF")
        c.fill=PatternFill("solid",fgColor="12304A")
    for rec in records:
        ws.append([rec.get(f) for f in FIELDS])
        for c in ws[ws.max_row]:
            if isinstance(c.value,str):
                c.data_type="s"  # Never execute spreadsheet formulas from issue text.
    for col,width in zip("ABCDEFG",(12,26,26,24,65,65,14)):
        ws.column_dimensions[col].width=width
    ws.freeze_panes="A2"
    ws.auto_filter.ref=ws.dimensions
    data=BytesIO()
    wb.save(data)
    return data.getvalue()
