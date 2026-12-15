"""Generate the demo clinic's triage trees into core/src/test/resources/demo/algorithms/.

DEMO CONTENT, NOT CLINICALLY REVIEWED. The questions and outcomes follow widely
published triage red flags so that a demo walk reads like a real consultation.
They are test data: never seeded by core, never for real patients.

Usage: python3 scripts/demo-data/gen_trees.py   (then: scripts/demo-data/seed-local.sh)
"""
import json
import os
import sys

OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..",
                   "core", "src", "test", "resources", "demo", "algorithms")
URG = {"emergency", "urgent", "routine", "self_care"}
ACT = {"book_appointment", "bypass_appointment", "recommend_pharmacy", "recommend_self_care"}
SPEC = {"therapist", "cardiologist", "neurologist", "ent", "dermatologist", "surgeon", "gastroenterologist"}

YES = ("yes", "Да", "Yes")
NO = ("no", "Нет", "No")

EMERG_ACT = (
    "Немедленно вызовите скорую помощь: 103 или 112. Не садитесь за руль сами.",
    "Call an ambulance immediately: 103 or 112. Do not drive yourself.",
)


def q(text_ru, text_en, *opts):
    return {
        "type": "question",
        "text": {"ru": text_ru, "en": text_en},
        "options": [{"value": v, "label": {"ru": r, "en": e}, "next": n} for (v, r, e), n in opts],
    }


def c(urgency, action, spec, diag, act, tests=(), prep=None, follow=None):
    return {
        "type": "conclusion",
        "urgency": urgency,
        "diagnosis": {"ru": diag[0], "en": diag[1]},
        "action": {"ru": act[0], "en": act[1]},
        "specialist": spec,
        "tests": list(tests),
        "additional_tests": [],
        "preparation": {t: {"ru": p[0], "en": p[1]} for t, p in (prep or {}).items()},
        "clinic_action": action,
        "follow_up_days": follow,
    }


def emergency(diag):
    return c("emergency", "bypass_appointment", None, diag, EMERG_ACT)


def tree(key, name, category, minutes, entry, nodes):
    return {
        "algorithm_id": key,
        "version": "1.0.0",
        "metadata": {"name": {"ru": name[0], "en": name[1]}, "category": category,
                     "age_group": "adult", "estimated_time_minutes": minutes},
        "entry_point": entry,
        "nodes": nodes,
    }


FASTING = ("Сдаётся натощак: последний приём пищи за 8–12 часов, воду пить можно.",
           "Taken fasting: last meal 8–12 hours before; you may drink water.")

TREES = [
    tree("clinic_headache", ("Головная боль", "Headache"), "headache", 2, "q_red", {
        "q_red": q("Есть ли что-то из этого: внезапная «самая сильная в жизни» боль, боль после удара головой, "
                   "температура вместе с напряжением мышц шеи, слабость в руке или ноге, нарушение речи или зрения?",
                   "Do you have any of these: a sudden \"worst ever\" headache, pain after a blow to the head, "
                   "fever together with a stiff neck, weakness in an arm or leg, trouble speaking or seeing?",
                   (YES, "c_emerg"), (NO, "q_bp")),
        "q_bp": q("Измеряли давление во время боли? Было ли оно выше 160/100?",
                  "Did you measure your blood pressure during the headache? Was it above 160/100?",
                  (("high", "Да, выше 160/100", "Yes, above 160/100"), "c_bp"),
                  (("normal", "Нет / не измерял(а)", "No / didn't measure"), "q_infect")),
        "q_infect": q("Есть ли температура, насморк, ломота в теле или боль в области лба и скул?",
                      "Do you have a fever, runny nose, body aches, or pain around the forehead and cheekbones?",
                      (YES, "c_infect"), (NO, "q_migraine")),
        "q_migraine": q("Боль пульсирующая, чаще с одной стороны, с тошнотой или раздражением от света и звуков?",
                        "Is the pain throbbing, usually on one side, with nausea or sensitivity to light and "
                        "sound?",
                        (YES, "c_migraine"), (NO, "q_freq")),
        "q_freq": q("Голова болит чаще 2 раз в неделю или дольше месяца?",
                    "Do you get headaches more than twice a week, or have they lasted longer than a month?",
                    (YES, "c_chronic"), (NO, "c_tension")),
        "c_emerg": emergency(("Такие признаки могут означать инсульт, кровоизлияние или менингит — это неотложное состояние.",
                              "These signs may mean a stroke, a brain bleed or meningitis — this is an emergency.")),
        "c_bp": c("urgent", "book_appointment", "therapist",
                  ("Головная боль на фоне высокого давления — возможен гипертонический криз.",
                   "Headache with high blood pressure — possibly a hypertensive crisis."),
                  ("Нужен осмотр терапевта в ближайшее время. Если давление выше 180/120 или появились боль в груди, "
                   "одышка или нарушение зрения — звоните 103.",
                   "You need to see a general practitioner soon. If your blood pressure is above 180/120 or you "
                   "develop chest pain, shortness of breath or vision problems — call 103."),
                  tests=["ЭКГ", "Общий анализ крови", "Биохимия крови"],
                  prep={"Биохимия крови": FASTING}),
        "c_infect": c("routine", "book_appointment", "therapist",
                      ("Похоже на головную боль при простуде или синусите.",
                       "Looks like a headache from a cold or sinusitis."),
                      ("Запишитесь к терапевту. Пейте больше жидкости; при температуре можно принять парацетамол.",
                       "Book a visit with a general practitioner. Drink plenty of fluids; for fever you can take paracetamol."),
                      tests=["Общий анализ крови"], follow=7),
        "c_migraine": c("routine", "book_appointment", "neurologist",
                        ("Признаки похожи на мигрень.", "The signs look like migraine."),
                        ("Запишитесь к неврологу, чтобы подобрать лечение. Ведите дневник приступов: когда начались, "
                         "что провоцирует, что помогает.",
                         "Book a visit with a neurologist to find the right treatment. Keep a headache diary: when "
                         "attacks start, what triggers them, what helps."),
                        follow=30),
        "c_chronic": c("routine", "book_appointment", "neurologist",
                       ("Частые или затяжные головные боли требуют обследования.",
                        "Frequent or long-lasting headaches need to be investigated."),
                       ("Запишитесь к неврологу. Не принимайте обезболивающие чаще 10 дней в месяц — это само по себе "
                        "может усиливать боль.",
                        "Book a visit with a neurologist. Do not take painkillers on more than 10 days a month — "
                        "that alone can make headaches worse."),
                       follow=30),
        "c_tension": c("self_care", "recommend_self_care", None,
                       ("Похоже на головную боль напряжения (стресс, усталость, долгая работа за экраном).",
                        "Looks like a tension headache (stress, tiredness, long hours at a screen)."),
                       ("Отдохните, проветрите помещение, выпейте воды, сделайте перерыв от экрана. Можно принять "
                        "ибупрофен или парацетамол. Если боль не проходит 3 дня — запишитесь к врачу.",
                        "Rest, air the room, drink some water and take a break from screens. You can take "
                        "ibuprofen or paracetamol. If the pain lasts 3 days — book a visit with a doctor."),
                       follow=3),
    }),
    tree("clinic_sore_throat", ("Боль в горле", "Sore throat"), "throat", 2, "q_red", {
        "q_red": q("Трудно дышать, не можете проглотить даже слюну, не открывается рот или изменился голос «как с горячей картошкой»?",
                   "Is it hard to breathe, can you not swallow even your saliva, can you not open your mouth, or does your voice sound muffled, \"like a hot potato\"?",
                   (YES, "c_emerg"), (NO, "q_tonsil")),
        "q_tonsil": q("Температура выше 38,5 °C и белый налёт на миндалинах, при этом кашля почти нет?",
                      "Is your temperature above 38.5 °C with white patches on the tonsils, and hardly any cough?",
                      (YES, "c_tonsil"), (NO, "q_long")),
        "q_long": q("Боль или осиплость голоса длится дольше 2 недель?",
                    "Has the pain or hoarseness lasted longer than 2 weeks?",
                    (YES, "c_long"), (NO, "c_viral")),
        "c_emerg": emergency(("Возможен абсцесс или отёк гортани — это угрожает дыханию.",
                              "Possible abscess or swelling of the larynx — this threatens your breathing.")),
        "c_tonsil": c("urgent", "book_appointment", "ent",
                      ("Похоже на бактериальную ангину (тонзиллит).", "Looks like bacterial tonsillitis (strep throat)."),
                      ("Нужен осмотр ЛОР-врача в ближайшие 1–2 дня: врач решит, нужны ли антибиотики. Не принимайте "
                       "антибиотики самостоятельно.",
                       "You need to see an ENT doctor within 1–2 days: the doctor will decide whether you need "
                       "antibiotics. Do not take antibiotics on your own."),
                      tests=["Мазок из зева на стрептококк", "Общий анализ крови"],
                      prep={"Мазок из зева на стрептококк": (
                          "Не ешьте, не пейте и не полощите горло за 2 часа до мазка.",
                          "Do not eat, drink or gargle for 2 hours before the swab.")},
                      follow=5),
        "c_long": c("routine", "book_appointment", "ent",
                    ("Затяжная боль в горле или осиплость требует осмотра гортани.",
                     "A lingering sore throat or hoarseness needs an examination of the larynx."),
                    ("Запишитесь к ЛОР-врачу. Откажитесь от курения и берегите голос до приёма.",
                     "Book a visit with an ENT doctor. Avoid smoking and rest your voice until the appointment."),
                    follow=14),
        "c_viral": c("self_care", "recommend_pharmacy", None,
                     ("Похоже на вирусный фарингит — обычно проходит сам за 5–7 дней.",
                      "Looks like viral pharyngitis — it usually clears up on its own in 5–7 days."),
                     ("Тёплое питьё, полоскания, пастилки от боли в горле из аптеки, при температуре — парацетамол. "
                      "Если через 5 дней не лучше или поднялась высокая температура — запишитесь к врачу.",
                      "Warm drinks, gargling, throat lozenges from the pharmacy, and paracetamol for fever. "
                      "If you are not better in 5 days or develop a high fever — book a visit with a doctor."),
                     follow=5),
    }),
    tree("clinic_chest_pain", ("Боль в груди", "Chest pain"), "chest", 2, "q_red", {
        "q_red": q("Давящая или сжимающая боль дольше 5 минут, отдаёт в руку, челюсть или спину, с потливостью, одышкой или слабостью?",
                   "Pressing or squeezing pain for more than 5 minutes, spreading to the arm, jaw or back, with sweating, shortness of breath or weakness?",
                   (YES, "c_emerg_heart"), (NO, "q_pe")),
        "q_pe": q("Внезапная одышка или боль при вдохе после долгой поездки, операции или с отёком одной ноги?",
                  "Sudden shortness of breath or pain on breathing in after a long journey or surgery, or with swelling of one leg?",
                  (YES, "c_emerg_pe"), (NO, "q_exert")),
        "q_exert": q("Боль появляется при ходьбе, подъёме по лестнице или нагрузке и проходит в покое?",
                     "Does the pain come on when walking, climbing stairs or exerting yourself, and ease at rest?",
                     (YES, "c_angina"), (NO, "q_type")),
        "q_type": q("На что больше похожа боль?", "What is the pain most like?",
                    (("touch", "Усиливается при нажатии на грудь или поворотах", "Worse when pressing on the chest or turning"), "c_msk"),
                    (("burn", "Жжение за грудиной после еды или лёжа", "Burning behind the breastbone after eating or lying down"), "c_gerd"),
                    (("other", "Ни то, ни другое", "Neither"), "c_unclear")),
        "c_emerg_heart": emergency(("Это может быть инфаркт миокарда.", "This may be a heart attack.")),
        "c_emerg_pe": emergency(("Это может быть тромбоэмболия лёгочной артерии.",
                                 "This may be a pulmonary embolism.")),
        "c_angina": c("urgent", "book_appointment", "cardiologist",
                      ("Боль при нагрузке может быть стенокардией — сердцу не хватает кислорода.",
                       "Pain on exertion may be angina — the heart is not getting enough oxygen."),
                      ("Нужен осмотр кардиолога в ближайшие дни. До приёма избегайте больших нагрузок. Если боль "
                       "появится в покое или не пройдёт за 5 минут — звоните 103.",
                       "You need to see a cardiologist in the next few days. Avoid heavy exertion until then. If the "
                       "pain comes on at rest or does not ease within 5 minutes — call 103."),
                      tests=["ЭКГ", "Липидный профиль", "Глюкоза крови"],
                      prep={"Липидный профиль": FASTING, "Глюкоза крови": FASTING}),
        "c_msk": c("routine", "book_appointment", "therapist",
                   ("Похоже на боль в мышцах или межрёберных суставах — обычно не опасна.",
                    "Looks like pain in the chest-wall muscles or rib joints — usually not dangerous."),
                   ("Запишитесь к терапевту, чтобы исключить другие причины. Можно принять ибупрофен, избегайте "
                    "резких движений.",
                    "Book a visit with a general practitioner to rule out other causes. You can take ibuprofen; "
                    "avoid sudden movements."),
                   tests=["ЭКГ"], follow=7),
        "c_gerd": c("routine", "book_appointment", "gastroenterologist",
                    ("Похоже на изжогу (гастроэзофагеальный рефлюкс).",
                     "Looks like heartburn (gastro-oesophageal reflux)."),
                    ("Запишитесь к гастроэнтерологу. Не ешьте за 3 часа до сна, приподнимите изголовье, ограничьте "
                     "кофе, алкоголь и жирное.",
                     "Book a visit with a gastroenterologist. Do not eat within 3 hours of bedtime, raise the head "
                     "of your bed, and cut down on coffee, alcohol and fatty food."),
                    follow=14),
        "c_unclear": c("urgent", "book_appointment", "therapist",
                       ("Причина боли в груди неясна — её нужно выяснить.",
                        "The cause of the chest pain is unclear — it needs to be found."),
                       ("Запишитесь к терапевту в ближайшие дни. При усилении боли, одышке или слабости — звоните 103.",
                        "Book a visit with a general practitioner in the next few days. If the pain gets worse, or you feel short of breath or weak — call 103."),
                       tests=["ЭКГ"]),
    }),
    tree("clinic_abdominal_pain", ("Боль в животе", "Abdominal pain"), "abdomen", 3, "q_red", {
        "q_red": q("Есть ли что-то из этого: сильная постоянная боль, твёрдый как доска живот, рвота с кровью, чёрный стул, обморок?",
                   "Do you have any of these: severe constant pain, a board-hard abdomen, vomiting blood, black stools, fainting?",
                   (YES, "c_emerg"), (NO, "q_append")),
        "q_append": q("Боль началась около пупка и сместилась вправо вниз, усиливается при ходьбе, есть температура или тошнота?",
                      "Did the pain start around the navel and move to the lower right, does it get worse when walking, do you have a fever or nausea?",
                      (YES, "c_append"), (NO, "q_where")),
        "q_where": q("Где болит больше всего?", "Where does it hurt most?",
                     (("ruq", "Справа под рёбрами", "On the right, under the ribs"), "q_fat"),
                     (("epi", "Вверху живота, «под ложечкой»", "Upper abdomen, \"in the pit of the stomach\""), "c_gastritis"),
                     (("diffuse", "По всему животу / внизу", "All over / lower abdomen"), "q_diarrhea")),
        "q_fat": q("Боль появляется после жирной или жареной пищи, может отдавать в правую лопатку?",
                   "Does the pain come on after fatty or fried food, and may it spread to the right shoulder blade?",
                   (YES, "c_gallbladder"), (NO, "c_gastritis")),
        "q_diarrhea": q("Есть понос или рвота меньше 3 дней, без крови?",
                        "Have you had diarrhoea or vomiting for less than 3 days, without blood?",
                        (YES, "c_gastroenteritis"), (NO, "c_ibs")),
        "c_emerg": emergency(("Это может быть кровотечение, прободение язвы или другое состояние, требующее срочной операции.",
                              "This may be bleeding, a perforated ulcer or another condition that needs urgent surgery.")),
        "c_append": c("emergency", "bypass_appointment", None,
                      ("Признаки похожи на аппендицит.", "The signs look like appendicitis."),
                      ("Вызовите скорую (103) или езжайте в приёмный покой хирургии. Не ешьте, не пейте и не принимайте "
                       "обезболивающие — это смазывает картину.",
                       "Call an ambulance (103) or go to a surgical emergency department. Do not eat, drink or take "
                       "painkillers — they can mask the symptoms.")),
        "c_gallbladder": c("urgent", "book_appointment", "surgeon",
                           ("Похоже на желчную колику (камни в желчном пузыре).",
                            "Looks like biliary colic (gallstones)."),
                           ("Запишитесь к хирургу в ближайшие дни, соблюдайте диету без жирного. Если поднялась "
                            "температура, появилась желтизна кожи или боль не проходит дольше 5 часов — звоните 103.",
                            "Book a visit with a surgeon in the next few days and avoid fatty food. If you develop a "
                            "fever, yellowing of the skin, or the pain lasts longer than 5 hours — call 103."),
                           tests=["УЗИ органов брюшной полости", "Биохимия крови"],
                           prep={"УЗИ органов брюшной полости": (
                               "Натощак: не есть 6–8 часов. За 2 дня исключите газированные напитки, капусту и бобовые.",
                               "Fasting: no food for 6–8 hours. For 2 days before, avoid fizzy drinks, cabbage and "
                               "beans."),
                               "Биохимия крови": FASTING}),
        "c_gastritis": c("routine", "book_appointment", "gastroenterologist",
                         ("Похоже на гастрит или язву желудка.", "Looks like gastritis or a stomach ulcer."),
                         ("Запишитесь к гастроэнтерологу. До приёма избегайте острого, алкоголя и ибупрофена/аспирина.",
                          "Book a visit with a gastroenterologist. Until then, avoid spicy food, alcohol and ibuprofen/aspirin."),
                         tests=["Дыхательный тест на Helicobacter pylori", "Общий анализ крови"],
                         prep={"Дыхательный тест на Helicobacter pylori": (
                             "Натощак; за 2 недели прекратите приём антибиотиков и препаратов от изжоги (по согласованию с врачом).",
                             "Fasting; stop antibiotics and heartburn medicines 2 weeks before (after checking with your doctor).")},
                         follow=14),
        "c_gastroenteritis": c("self_care", "recommend_self_care", None,
                               ("Похоже на кишечную инфекцию или пищевое отравление.",
                                "Looks like a stomach bug or food poisoning."),
                               ("Пейте часто и понемногу: вода, регидратационный раствор из аптеки. Если не можете пить, "
                                "моча тёмная и редкая, появилась кровь в стуле или симптомы дольше 3 дней — обратитесь к врачу.",
                                "Drink small amounts often: water, or an oral rehydration solution from the pharmacy. If you "
                                "cannot keep fluids down, your urine is dark and scant, there is blood in your stool, or "
                                "symptoms last more than 3 days — see a doctor."),
                               follow=3),
        "c_ibs": c("routine", "book_appointment", "gastroenterologist",
                   ("Повторяющаяся боль, вздутие или изменение стула требуют обследования кишечника.",
                    "Recurring pain, bloating or changes in bowel habit need a bowel check-up."),
                   ("Запишитесь к гастроэнтерологу. Записывайте, после какой еды становится хуже.",
                    "Book a visit with a gastroenterologist. Note down which foods make it worse."),
                   tests=["Общий анализ крови", "Анализ кала на скрытую кровь"], follow=30),
    }),
    tree("clinic_back_pain", ("Боль в спине", "Back pain"), "back", 2, "q_red", {
        "q_red": q("Есть ли онемение в паху, потеря контроля над мочеиспусканием или стулом, нарастающая слабость в ногах?",
                   "Do you have numbness in the groin, loss of bladder or bowel control, or increasing weakness in your legs?",
                   (YES, "c_emerg"), (NO, "q_kidney")),
        "q_kidney": q("Есть температура, боль сбоку в пояснице или жжение при мочеиспускании?",
                      "Do you have a fever, pain in the side of your lower back, or burning when you pass urine?",
                      (YES, "c_kidney"), (NO, "q_sciatica")),
        "q_sciatica": q("Боль отдаёт в ногу ниже колена, есть онемение или покалывание в ноге?",
                        "Does the pain spread down the leg below the knee, with numbness or tingling in the leg?",
                        (YES, "c_sciatica"), (NO, "q_duration")),
        "q_duration": q("Как долго болит?", "How long has it hurt?",
                        (("short", "Меньше 6 недель", "Less than 6 weeks"), "c_strain"),
                        (("long", "Дольше 6 недель", "More than 6 weeks"), "c_chronic")),
        "c_emerg": emergency(("Это может быть сдавление нервных корешков (синдром конского хвоста) — нужна срочная помощь.",
                              "This may be compression of the nerve roots (cauda equina syndrome) — you need urgent help.")),
        "c_kidney": c("urgent", "book_appointment", "therapist",
                      ("Возможна инфекция почек (пиелонефрит) или почечная колика.",
                       "Possible kidney infection (pyelonephritis) or renal colic."),
                      ("Нужен осмотр терапевта в течение суток. Пейте больше воды. При температуре выше 39 °C, "
                       "рвоте или нестерпимой боли — звоните 103.",
                       "You need to see a general practitioner within 24 hours. Drink more water. If your temperature "
                       "is above 39 °C, you are vomiting, or the pain is unbearable — call 103."),
                      tests=["Общий анализ мочи", "Общий анализ крови", "УЗИ почек"],
                      prep={"Общий анализ мочи": (
                          "Утренняя порция мочи в стерильный контейнер после гигиены.",
                          "First-morning urine, collected in a sterile container after washing.")}),
        "c_sciatica": c("routine", "book_appointment", "neurologist",
                        ("Похоже на защемление нервного корешка (радикулопатия, «ишиас»).",
                         "Looks like a pinched nerve root (radiculopathy, \"sciatica\")."),
                        ("Запишитесь к неврологу. Сохраняйте умеренную активность, постельный режим не нужен; можно "
                         "принять ибупрофен.",
                         "Book a visit with a neurologist. Stay moderately active — bed rest is not needed; you can "
                         "take ibuprofen."),
                        tests=["МРТ поясничного отдела позвоночника"], follow=14),
        "c_strain": c("self_care", "recommend_self_care", None,
                      ("Похоже на растяжение мышц спины — обычно проходит за 2–4 недели.",
                       "Looks like a back muscle strain — it usually settles in 2–4 weeks."),
                      ("Двигайтесь в комфортном темпе, избегайте подъёма тяжестей, тепло на поясницу, при боли — ибупрофен. "
                       "Если через 2 недели не лучше — запишитесь к врачу.",
                       "Keep moving at a comfortable pace, avoid heavy lifting, apply warmth to the lower back, and take ibuprofen for pain. "
                       "If you are not better in 2 weeks — book a visit with a doctor."),
                      follow=14),
        "c_chronic": c("routine", "book_appointment", "neurologist",
                       ("Хроническая боль в спине требует обследования и плана лечения.",
                        "Chronic back pain needs an assessment and a treatment plan."),
                       ("Запишитесь к неврологу. Регулярная лечебная физкультура помогает больше, чем покой.",
                        "Book a visit with a neurologist. Regular therapeutic exercise helps more than rest."),
                       follow=30),
    }),
    tree("clinic_cough_fever", ("Кашель и температура", "Cough and fever"), "respiratory", 2, "q_red", {
        "q_red": q("Есть одышка в покое, синеватые губы, спутанность сознания или боль в груди при дыхании с высокой температурой?",
                   "Are you short of breath at rest, are your lips bluish, are you confused, or do you have chest pain on breathing with a high fever?",
                   (YES, "c_emerg"), (NO, "q_pneumonia")),
        "q_pneumonia": q("Температура выше 38 °C держится больше 3 дней или вернулась после улучшения?",
                         "Has a temperature above 38 °C lasted more than 3 days, or come back after you got better?",
                         (YES, "c_pneumonia"), (NO, "q_long")),
        "q_long": q("Кашель длится дольше 3 недель?", "Has the cough lasted longer than 3 weeks?",
                    (YES, "c_long"), (NO, "c_viral")),
        "c_emerg": emergency(("Это может быть тяжёлая пневмония или дыхательная недостаточность.",
                              "This may be severe pneumonia or respiratory failure.")),
        "c_pneumonia": c("urgent", "book_appointment", "therapist",
                         ("Длительная высокая температура с кашлем — нужно исключить пневмонию.",
                          "A prolonged high fever with a cough — pneumonia needs to be ruled out."),
                         ("Нужен осмотр терапевта сегодня или завтра. Пейте больше жидкости.",
                          "You need to see a general practitioner today or tomorrow. Drink plenty of fluids."),
                         tests=["Рентген грудной клетки", "Общий анализ крови", "С-реактивный белок"]),
        "c_long": c("routine", "book_appointment", "therapist",
                    ("Кашель дольше 3 недель требует обследования лёгких.",
                     "A cough lasting more than 3 weeks needs a lung check-up."),
                    ("Запишитесь к терапевту. Если курите — это хороший момент бросить.",
                     "Book a visit with a general practitioner. If you smoke, this is a good moment to quit."),
                    tests=["Флюорография", "Общий анализ крови"], follow=14),
        "c_viral": c("self_care", "recommend_pharmacy", None,
                     ("Похоже на ОРВИ — обычно проходит за 7–10 дней.", "Looks like a common cold (viral respiratory infection) — it usually clears up in 7–10 days."),
                     ("Отдых, тёплое питьё, при температуре — парацетамол, от кашля — средства из аптеки по совету "
                      "фармацевта. Если станет хуже или температура держится больше 3 дней — запишитесь к врачу.",
                      "Rest, warm drinks, paracetamol for fever, and a cough remedy from the pharmacy on the "
                      "pharmacist's advice. If you get worse or the fever lasts more than 3 days — book a visit with a doctor."),
                     follow=5),
    }),
    tree("clinic_skin_rash", ("Сыпь и изменения кожи", "Rash and skin changes"), "skin", 2, "q_red", {
        "q_red": q("Сыпь появилась вместе с отёком губ, лица или языка, затруднённым дыханием или головокружением?",
                   "Did the rash appear together with swelling of the lips, face or tongue, difficulty breathing or dizziness?",
                   (YES, "c_emerg_ana"), (NO, "q_petechia")),
        "q_petechia": q("Есть высокая температура и тёмно-красные пятна, которые не бледнеют, если прижать к ним стакан?",
                        "Do you have a high fever and dark red spots that do not fade when you press a glass against them?",
                        (YES, "c_emerg_mening"), (NO, "q_mole")),
        "q_mole": q("Речь о родинке, которая меняет форму, цвет, размер, кровоточит или чешется?",
                    "Is it about a mole that is changing shape, colour or size, bleeding or itching?",
                    (YES, "c_mole"), (NO, "q_new")),
        "q_new": q("Сыпь появилась после нового лекарства, косметики, еды или контакта с растениями?",
                   "Did the rash appear after a new medicine, cosmetic, food or contact with plants?",
                   (YES, "c_allergy"), (NO, "c_derm")),
        "c_emerg_ana": emergency(("Это может быть анафилаксия — тяжёлая аллергическая реакция.",
                                  "This may be anaphylaxis — a severe allergic reaction.")),
        "c_emerg_mening": emergency(("Такая сыпь с температурой может быть признаком менингококковой инфекции.",
                                     "A rash like this with a fever may be a sign of meningococcal infection.")),
        "c_mole": c("urgent", "book_appointment", "dermatologist",
                    ("Изменяющаяся родинка требует осмотра, чтобы исключить меланому.",
                     "A changing mole needs to be examined to rule out melanoma."),
                    ("Запишитесь к дерматологу в ближайшие 1–2 недели. Не травмируйте и не удаляйте родинку сами; "
                     "сфотографируйте её с линейкой для сравнения.",
                     "Book a visit with a dermatologist within 1–2 weeks. Do not injure or remove the mole yourself; "
                     "photograph it next to a ruler for comparison."),
                    tests=["Дерматоскопия"]),
        "c_allergy": c("self_care", "recommend_pharmacy", None,
                       ("Похоже на аллергический или контактный дерматит.",
                        "Looks like allergic or contact dermatitis."),
                       ("Прекратите контакт с вероятным источником. Антигистаминное средство из аптеки поможет от зуда. "
                        "Если сыпь распространяется или не проходит за 5 дней — запишитесь к дерматологу. Если "
                        "сыпь после лекарства — сообщите врачу, который его назначил.",
                        "Stop contact with the likely cause. An antihistamine from the pharmacy will help with the itch. "
                        "If the rash spreads or does not clear in 5 days — book a visit with a dermatologist. If the "
                        "rash followed a medicine — tell the doctor who prescribed it."),
                       follow=5),
        "c_derm": c("routine", "book_appointment", "dermatologist",
                    ("Причину сыпи лучше установить на осмотре: это может быть экзема, псориаз, грибок или инфекция.",
                     "The cause of the rash is best found at an examination: it may be eczema, psoriasis, a fungal or another infection."),
                    ("Запишитесь к дерматологу. До приёма не мажьте сыпь гормональными мазями — это может помешать диагнозу.",
                     "Book a visit with a dermatologist. Until then, do not apply steroid creams to the rash — they can interfere with the diagnosis."),
                    follow=14),
    }),
    tree("clinic_heart_bp", ("Сердцебиение и давление", "Palpitations and blood pressure"), "cardio", 2, "q_red", {
        "q_red": q("Есть обморок, боль в груди, сильная одышка или давление выше 180/120 с головной болью или нарушением зрения?",
                   "Have you fainted, or do you have chest pain, severe shortness of breath, or blood pressure above 180/120 with a headache or vision problems?",
                   (YES, "c_emerg"), (NO, "q_what")),
        "q_what": q("Что беспокоит больше?", "What bothers you most?",
                    (("palp", "Сердцебиение, перебои в работе сердца", "Palpitations, skipped or irregular heartbeats"), "q_trigger"),
                    (("bp", "Повышенное давление", "High blood pressure"), "q_bp")),
        "q_trigger": q("Сердцебиение бывает только после кофе, энергетиков, алкоголя или сильного стресса и быстро проходит?",
                       "Do the palpitations happen only after coffee, energy drinks, alcohol or severe stress, and pass quickly?",
                       (YES, "c_benign"), (NO, "c_arrhythmia")),
        "q_bp": q("Давление при повторных измерениях в покое выше 140/90?",
                  "Is your blood pressure above 140/90 on repeated readings at rest?",
                  (YES, "c_hypertension"), (NO, "c_benign")),
        "c_emerg": emergency(("Это может быть гипертонический криз, инфаркт или опасная аритмия.",
                              "This may be a hypertensive crisis, a heart attack or a dangerous arrhythmia.")),
        "c_arrhythmia": c("urgent", "book_appointment", "cardiologist",
                          ("Перебои в работе сердца без явной причины могут быть аритмией.",
                           "Irregular heartbeats without an obvious cause may be an arrhythmia."),
                          ("Запишитесь к кардиологу в ближайшие дни. Если во время приступа есть возможность — "
                           "запишите ЭКГ или пульс на смарт-часах.",
                           "Book a visit with a cardiologist in the next few days. If you can, record an ECG or your "
                           "pulse on a smartwatch during an episode."),
                          tests=["ЭКГ", "Холтеровское мониторирование", "Гормоны щитовидной железы (ТТГ)"]),
        "c_hypertension": c("routine", "book_appointment", "cardiologist",
                            ("Повторно повышенное давление похоже на артериальную гипертензию.",
                             "Repeatedly raised blood pressure looks like hypertension."),
                            ("Запишитесь к кардиологу. До приёма измеряйте давление утром и вечером и записывайте "
                             "результаты; ограничьте соль.",
                             "Book a visit with a cardiologist. Until then, measure your blood pressure morning and "
                             "evening and write down the readings; cut down on salt."),
                            tests=["ЭКГ", "Биохимия крови", "Общий анализ мочи"],
                            prep={"Биохимия крови": FASTING}, follow=30),
        "c_benign": c("self_care", "recommend_self_care", None,
                      ("Похоже на безопасную реакцию на кофеин, стресс или недосып.",
                       "Looks like a harmless reaction to caffeine, stress or lack of sleep."),
                      ("Сократите кофе и энергетики, высыпайтесь, больше двигайтесь. Если эпизоды станут чаще или "
                       "появятся головокружение или слабость — запишитесь к кардиологу.",
                       "Cut down on coffee and energy drinks, get enough sleep and move more. If the episodes become "
                       "more frequent or you get dizziness or weakness — book a visit with a cardiologist."),
                      follow=14),
    }),
]


def validate(t):
    nodes = t["nodes"]
    assert t["entry_point"] in nodes, t["algorithm_id"]
    reached, todo = set(), [t["entry_point"]]
    while todo:
        n = todo.pop()
        if n in reached:
            continue
        reached.add(n)
        node = nodes[n]
        if node["type"] == "question":
            for o in node["options"]:
                assert o["next"] in nodes, (t["algorithm_id"], n, o["next"])
                assert set(o["label"]) == {"ru", "en"}
                todo.append(o["next"])
            assert set(node["text"]) == {"ru", "en"}
        else:
            assert node["urgency"] in URG and node["clinic_action"] in ACT
            assert node["specialist"] is None or node["specialist"] in SPEC
            assert (node["clinic_action"] == "book_appointment") == (node["specialist"] is not None), (t["algorithm_id"], n)
            assert set(node["diagnosis"]) == set(node["action"]) == {"ru", "en"}
            for k in node["preparation"]:
                assert k in node["tests"], (t["algorithm_id"], n, k)
    assert reached == set(nodes), (t["algorithm_id"], set(nodes) - reached)


for t in TREES:
    validate(t)
    with open(os.path.join(OUT, f"{t['algorithm_id']}-v1.0.0.json"), "w", encoding="utf-8") as f:
        json.dump(t, f, ensure_ascii=False, indent=2)
specs = sorted({n["specialist"] for t in TREES for n in t["nodes"].values() if n.get("specialist")})
print(len(TREES), "trees ok; specialists:", ", ".join(specs), file=sys.stderr)
