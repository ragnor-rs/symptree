package ingress

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
)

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

func Decode(data []byte) (OutcomeEnvelope, error) {
	var envelope OutcomeEnvelope

	dec := json.NewDecoder(bytes.NewReader(data))
	dec.DisallowUnknownFields()
	err := dec.Decode(&envelope)

	if err != nil {
		return OutcomeEnvelope{}, err
	} else if secondErr := dec.Decode(&envelope); !errors.Is(secondErr, io.EOF) {
		return OutcomeEnvelope{}, errors.New("extra content not allowed")
	}

	return envelope, nil
}
