package ingress

type GoalKey string

const (
	GoalSymptomConsultation GoalKey = "symptom_consultation"
	GoalAppointmentBooking  GoalKey = "appointment_booking"
	GoalServiceInfo         GoalKey = "service_info"
)

type Welcome struct {
	Type  string    `json:"type"`
	Goals []GoalKey `json:"goals"`
}

type OutcomeEnvelope struct {
	Lang     string    `json:"lang"`
	Outcomes []Welcome `json:"outcomes"`
}
